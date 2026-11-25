# Detecting a JVM OutOfMemoryError from the customer side

How a customer can detect `Terminating due to java.lang.OutOfMemoryError: Java heap space` on
the Akka platform, without access to Kubernetes events. Measured on 2026-11-25 against
`pulse-core` in `eduardo-playground-dev` (dev context, `aws-us-east-2`, `g1.general.x-small`,
Akka SDK 3.7.0-M1, runtime 1.7.8).

## Summary

| Channel | OOM visible? | Notes |
|---------|--------------|-------|
| `akka service logs` (snapshot) | No, after the restart | Returns only the current container. The crashed container's output is gone. |
| `akka service logs -f` (live) | Yes | Shows the OOM, the heap dump attempt and the `Terminating` line, then the restart. |
| Lifecycle events in `akka service logs` | No | No event for the container exit or restart. Only an `Unhealthy` readiness warning during startup. |
| Exported logs (OTLP) | Yes, by design | The collector tails one file per container run, so the crashed run is shipped. Confirmed in Dynatrace. |
| Exported metrics (OTLP) | Indirectly | Heap usage before the crash, and process start time after it. No OOM or restart counter. |
| Heap dump export | Yes, if configured | The JVM already writes a dump on OOM. The `heapDump` observability setting uploads it. |
| `akka service get` / status | Weakly | Status goes `Unavailable`, then `Ready`. `Started at` moves forward. No restart count. |

Recommended customer alert: a log-based alert (for example a Dynatrace log event) on the exported log line
`Terminating due to java.lang.OutOfMemoryError`, plus a heap usage alert on
`jvm.memory.used_after_last_gc` close to `jvm.memory.limit` as the early warning.

## Reproduce

`POST /pulse/probes/oom` fills the heap on a background thread after 1 second. The response
reports the instance and the JVM arguments the platform set.

```shell
curl -X POST https://<pulse-core-host>/pulse/probes/oom
```

Platform JVM flags on the instance (relevant subset):

```
-XX:MaxRAMPercentage=50
-XX:+ExitOnOutOfMemoryError
-XX:+HeapDumpOnOutOfMemoryError
-XX:HeapDumpPath=/tmp/heapdump/<project-id>-<service>.hprof
```

Max heap on `g1.general.x-small`: 648740864 bytes (about 619 MiB).

## Logs

### Live follow

`akka service logs pulse-core -f` printed this sequence (second OOM of the session):

```
12:00:16.308 {"logger":"com.example.api.OomProbeEndpoint","message":"OOM probe triggered ..."}
12:00:18.177 java.lang.OutOfMemoryError: Java heap space
12:00:18.177 Dumping heap to /tmp/heapdump/83354c12-...-pulse-core.hprof ...
12:00:18.177 Unable to create /tmp/heapdump/83354c12-...-pulse-core.hprof: File exists
12:00:18.177 Terminating due to java.lang.OutOfMemoryError: Java heap space
log stream closed: pulse-core
12:00:28.980 Detected sdk version 3.7
...
12:00:43.126 Service [pulse-core] started
```

The JVM lines are plain text on stderr, not JSON. Filter on the text, not on `severity`.

### Snapshot after the restart

`akka service logs pulse-core --tail -1` after the first OOM started at the new container's
first line (`Detected sdk version 3.7`). The probe's WARN line and the `Terminating` line were
not there. The CLI reads the current container only. A customer who looks after the fact sees a
fresh startup and nothing else.

The pod name stays the same (`pulse-core-bf8c4bd4f-ng7c2`): the container restarts in place,
the pod is not replaced.

### Exported logs

The observability sidecar (`otelcol-kalix`) has a `filelog` receiver that watches:

```
/var/log/pods/<project-id>_<pod>_<uid>/kalix-embedded/0.log
/var/log/pods/<project-id>_<pod>_<uid>/kalix-embedded/1.log
/var/log/pods/<project-id>_<pod>_<uid>/kalix-embedded/2.log
```

Kubernetes writes one file per container run (`0.log` is the first run, `1.log` after the
first OOM, `2.log` after the second). The sidecar did not restart, so it kept reading the
crashed runs' files. The `Terminating` line therefore reaches every configured logs exporter.
This is the only customer channel that keeps the OOM evidence after the restart.

Log filter (`filter/userLogs`, from the deployment operator in the kalix repo,
`kalix_observability_controller.go`):

- The pipeline is `filelog` -> `resourcedetection/env` -> `filter/userLogs` -> logs exporters.
- Lines that look like JSON are parsed. Their fields, including `origin` and `severity`,
  become attributes.
- The filter drops only records with `origin == "runtime"` below `runtimeLogs.minSeverity`
  (default `warn`). With `minSeverity: none` it drops all `origin == "runtime"` records.
  Before #16505 (2026-08-18) it always dropped all `origin == "runtime"` records.
- There is no allow-list on `origin == "sdk"`. Records without `origin` always pass.

The JVM OOM lines are plain stderr text, not JSON. They have no `origin` and no severity
(`SEVERITY_NUMBER_UNSPECIFIED`), so they are exported. Each record carries the resource
attributes `kalix_project`, `kalix_service`, `kalix_instance` and `kalix_region`, and the
attribute `stream=stderr`. Search the body for `Terminating due to java.lang.OutOfMemoryError`.
Do not filter on `origin` or `severity`: that hides these lines.

Before #16859 (2026-09-28) the receiver read only `0.log`, so log export stopped at the first
in-place restart. This dev region runs the fixed version (the agent watched `1.log` and
`2.log`).

Exporters configured for the project (`akka project observability get`). All are default
exporters, so they receive logs, metrics and traces. No signal-specific exporters are set.

| Collector id | Destination |
|--------------|-------------|
| `otlphttp/global-0` (inferred, no errors logged) | Grafana Cloud, `otlp-gateway-prod-eu-west-2.grafana.net/otlp` |
| `otlphttp/global-1` | New Relic, `otlp.nr-data.net` |
| `otlphttp/global-2` | Dynatrace, `fhv97250.live.dynatrace.com/api/v2/otlp` |

Confirmed in Dynatrace: both `Terminating` lines arrived. Query (Logs app or a Notebook):

```
fetch logs
| filter kalix_service == "pulse-core"
| filter matchesPhrase(content, "Terminating due to java.lang.OutOfMemoryError")
| fields timestamp, kalix_instance, kalix_region, stream, content
```

The JVM lines have no severity, so do not filter on `loglevel` or `status`. Grafana not
checked. In this project New Relic rejected every export
with HTTP 402 and Dynatrace rejected some metric types (see below). Grafana showed no errors.

## Metrics

The runtime exports two sets of JVM metrics, both enabled by default:

- OpenTelemetry runtime metrics (`opentelemetry-runtime-telemetry-java17`, received on
  `otlp/metrics`): `jvm.memory.used`, `jvm.memory.limit`, `jvm.memory.used_after_last_gc`,
  `jvm.gc.duration`, `jvm.thread.count`, and others, by memory pool.
- Legacy Prometheus JVM metrics (Prometheus `client_java` `JvmMetrics`, scraped by
  `prometheus/kalixSidecar`): `jvm_memory_used_bytes`, `jvm_gc_collection_seconds`,
  `process_start_time_seconds`, and others.

No metric counts OOMs or container restarts. The collector has no Kubernetes receiver, so
`kube_pod_container_status_restarts_total` and similar are not exported. Use:

- **Before the crash:** `jvm.memory.used_after_last_gc` for the old generation pool close to
  `jvm.memory.limit`, or rising `jvm.gc.duration`. A heap that stays full after GC is the
  precursor of this OOM.
- **After the crash:** a change in `process_start_time_seconds` for the same instance, a reset
  of cumulative counters, or a gap in all series for the instance. Measured here: the new JVM
  started 10 to 15 seconds after the OOM and the service was ready 25 to 30 seconds after it.

Not verified: which of these names arrive in a backend.

## Heap dumps

The JVM writes a dump on OOM to a fixed path per project and service. Configure the
`heapDump` section of the observability descriptor (AWS S3 or platform-managed storage) to
upload it. Akka support must enable the feature for the region. A new dump object in the
bucket is a reliable OOM signal. Not configured or tested in this project.

Issue found: the dump path has no timestamp or pod suffix, and `/tmp/heapdump` survives the
container restart. The second OOM in the same pod printed
`Unable to create ...hprof: File exists` and wrote no dump. Unclear whether the upload
process deletes the file when `heapDump` is configured. If not, only the first OOM per pod
produces a dump.

## Service status

`akka service list` showed `Unavailable` with 0 instances during the restart, then `Ready`.
`akka service get` shows `Started at` as the latest container start and a `NotReady`
condition with a new `lastTransitionTime`. No restart count. Nothing pushes these changes to
the customer; they only see them by polling.

## Exporter state in this project

From `akka service logs pulse-core --instance=false --lifecycle=false --observability`:

- `otlphttp/global-1` (New Relic): HTTP 402 on logs, metrics and traces. All data dropped.
- `otlphttp/global-2` (Dynatrace): HTTP 400 for monotonic sums, histograms and summaries,
  for example `jvm.gc.duration`, `jvm_gc_collection_seconds`, `network_egress_bytes`.
- Grafana: no errors in the agent log.

## Gaps

- No Kubernetes events for container termination (`OOMKilled`, `BackOff`, exit code).
- `akka service logs` has no option for the previous container (`kubectl logs --previous`).
- No restart counter in metrics or in `akka service get`.
- Heap dump path collides on the second OOM in a pod.
