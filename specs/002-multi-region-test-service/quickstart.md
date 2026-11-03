# Quickstart: Multi-Region Test Scenarios

**Date**: 2026-08-05
**Feature**: `002-multi-region-test-service`

This guide shows how to exercise the multi-region scenarios. Most validation is
operational: deploy to two regions and observe behavior. Topic behavior can be
exercised locally with a broker. Automated tests cover single-region behavior only.

Base URL local: `http://localhost:9000`. Two-region base URLs: the two region
route hostnames from `akka service ... expose`.

---

## A. Local: topic publishing (single region)

Enable a local broker only when exercising topics:

```shell
# Kafka at localhost:9092 (default), or use the Pub/Sub emulator
mvn compile exec:java -Dakka.javasdk.dev-mode.eventing.support=kafka
```

Create records, then read the topic counter:

```shell
curl -X POST http://localhost:9000/pulse/ese/test-1/create \
  -H "Content-Type: application/json" \
  -d '{"name":"my-record","value":"hello","delaySeconds":0}'

curl http://localhost:9000/pulse/topic-counter/synthetic-record-events
# origin-only mode → messageCount increments once per event
```

Switch mode by editing `application.conf` (`pulse.topic.publish-mode = every-region`)
and restarting. In a single region the count is the same; the difference appears only
across regions (see section C).

---

## B. Deploy to two regions

```shell
# Build and push the image
mvn clean install -DskipTests
akka service deploy akka-pulse akka-pulse:tag --push

# Ensure the project has two regions; add one if needed
akka project regions list
akka project regions add gcp-us-east1

# Choose primary selection mode via the service descriptor (service.yaml):
#
#   service:
#     replication:
#       mode: replicated-read
#       replicatedRead:
#         primarySelectionMode: pinned-region   # or request-region (Akka default)
#
akka service apply -f service.yaml

# For pinned-region, set the project primary
akka project regions set-primary gcp-europe-west1
```

Configure the project broker once (for topic scenarios):

```shell
akka projects config set broker --broker-service kafka ...   # or google-pubsub
```

---

## C. Application logic scenarios (AL-*)

| Scenario | Steps |
|----------|-------|
| AL-1 create/read | `POST /pulse/ese/r1/create` on Region A → `GET /pulse/ese/r1` on Region B (expect eventual value) |
| AL-2 update/read | `POST /pulse/ese/r1/update` on A → `GET` on B (expect new value + version) |
| AL-3 rapid writes | Loop updates on A → read on B until final value converges |
| AL-4 KVE set/delete | `POST /pulse/kve/e1` on A → `GET` on B; `DELETE` on A → `GET` on B returns empty |
| AL-5 view from non-primary | `GET /pulse/view/all` on B after creating on A |
| AL-6 workflow start/query | `POST /pulse/workflows/wf1/start` on A → `GET /pulse/workflows/wf1` on B |
| AL-7 workflow compensation | start with `mode=trigger-failure` → status `COMPENSATED` |
| AL-8 consumer counter | create records → `GET /pulse/consumers/synthetic-record-counter` (once per event) |
| AL-9 timed action | `POST /pulse/timers/t1/schedule` → observe the timer fires; check it runs in the expected region with no duplicate execution. **Observation only** — Akka documents no multi-region guarantee for Timed Actions (see plan.md risks) |
| AL-10 validation on non-primary | send an invalid write to B → expect the same error the primary returns |
| AL-11 topic origin-only | create on A → `GET /pulse/topic-counter/...` = events (no duplicates) |
| AL-12 topic every-region | redeploy in `every-region` mode → count = events × regions |
| AL-13 topic subject/metadata | inspect broker message: `ce-subject` = recordId, `ce-origin-region` set |

---

## D. Operational scenarios (OP-*)

```shell
# OP-1 down a region
akka project settings down-region --region gcp-us-east1
# → traffic served by the surviving region

# OP-2 bring it back
akka project settings bring-up-region --region gcp-us-east1
# → replication lag high then ~zero in Control Tower

# OP-3 switch primary (pinned mode)
akka project regions set-primary gcp-us-east1

# OP-10 region identity
curl https://<region-a-host>/pulse/health   # → "region": "<region A>"
curl https://<region-b-host>/pulse/health   # → "region": "<region B>"
```

- **OP-8 replication lag**: observe in the Control Tower replication section (lag =
  time from event creation to receipt in the other region).

---

## E. Dependency & integration scenarios (DI-*)

- **DI-1 consumer restart**: pause/resume the service in a region; the consumer
  resumes from its last position.
- **DI-2 view rebuild**: views rebuild from replicated events after data loss.
- **DI-4 broker unavailable**: stop the broker during publishing; on recovery,
  events are retried, no permanent loss.
- **DI-5 origin region fails before publish**: down the origin region between a write
  and its publish; in `origin-only` mode that one message is not republished
  elsewhere (documented limitation — see `contracts/topic-messaging.md`).

---

## F. Throughput (SC-007)

Drive a spike across both regions using the existing BurstEndpoint and confirm no
degradation and that replication keeps up.

```shell
# Fire 100 parallel operations at the ESE target; repeat against each region host
curl -X POST https://<region-a-host>/pulse/burst/ \
  -H "Content-Type: application/json" \
  -d '{"target":"ese","count":100,"delaySeconds":0}'
```

Confirm the burst summary reports all requests succeeded, and reads from the other
region converge within SC-001 (5s). Hit both region hosts to reach ≥100 ops/sec across regions.

---

## G. Assumption probes (US8)

The probes under `/pulse/probe/...` name the region where each handler ran (`handledIn`), and
the endpoint adds `callMicros`, the component call time inside the service. Results of the
2026-09 two-region run: `results-2026-09.md`.

Deploy with a descriptor that sets the primary selection mode explicitly:

```shell
akka services apply -f deploy/multi-region/pulse-core-request-region.yaml   # or -pinned-region, -none
```

A route created while the project has one region keeps that region's hostname. After adding a
region, create a regional route for it with the hostname generated there:

```shell
akka project hostnames list
akka routes create pulse-core-<region> --hostname <generated hostname in that region> \
  --path /=pulse-core --region <region>
```

The original route stays global and syncs to the new region as `NotConfigured`. Make it regional
in its own region, then delete the copy that `--force-regional` leaves in the new region:

```shell
akka routes update pulse-core -f <route file> --region <first region> --force-regional
akka routes delete pulse-core --region <new region>
```

`deploy/multi-region/project.yaml` declares the resulting layout: one regional route per region
and hostname, each with a `/pulse/sse` rule that sets `allowStreaming`.

Under `request-region`, first writes to new entities fail for minutes after a deploy, restart or
region add. Wait for them to settle before measuring:

```shell
scripts/mr-settle.sh 20 https://<region-a-host> https://<region-b-host>
```

Run the probes (H1-H11), writing raw responses to `results/<run-id>/`:

```shell
scripts/mr-probe.sh https://<region-a-host> https://<region-b-host> <run-id>
```

Workflow failover (H12): start a running and a paused workflow in region A, mark A down while
the running workflow is still in its step, then check from region B:

```shell
scripts/mr-failover.sh setup https://<region-a-host> <run-id>
akka project settings down-region <region-a> <region-b>
scripts/mr-failover.sh check https://<region-a-host> https://<region-b-host> <run-id>
akka project settings bring-up-region <region-a>
```

Late-region scenario (H13): seed a single-region deploy, add a region, then check:

```shell
scripts/mr-late-region.sh seed https://<region-a-host> <run-id>
akka projects regions add <region-b>
scripts/mr-late-region.sh check https://<region-a-host> https://<region-b-host> <run-id>
```

---

## Success criteria checks

| SC | Check |
|----|-------|
| SC-001 | Read on B within 5s of write on A |
| SC-002 | Read latency < 500ms from either region |
| SC-003 | Down a region → surviving region serves within 30s |
| SC-004 | Bring up a downed region (~1000 records) → catches up within 2 min (Control Tower lag → ~0) |
| SC-006 | Consumer counter = one per event |
| SC-007 | ≥100 concurrent ops/sec across both regions via BurstEndpoint, no degradation |
| SC-009 | Topic counter = one per event in origin-only mode (zero duplicates) |
