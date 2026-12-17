#!/usr/bin/env bash
# Helper for the canary pipeline. Every deploy step applies a project descriptor
# (`akka project apply`). The CLI is used directly only to read state.
#
# Required environment: SERVICE, PRIMARY_REGION, REGIONS (space separated).
set -euo pipefail

TEMPLATE=${TEMPLATE:-deploy/canary/pulse-core.yaml}
OUT=${RUNNER_TEMP:-/tmp}/canary
mkdir -p "$OUT"

ak() { akka --timeout 120s --disable-prompt "$@"; }

svc_json() { ak service get "$SERVICE" --region "$1" -o json; }

# Prints "<image> <sync mode> <status>" for a region.
state() {
  svc_json "$1" | jq -r '[.service.spec.containers[0].image,
    (.service.spec.resourceSync.mode // "global"), .service.status.summary] | join(" ")'
}

# Writes the service entry that is deployed in a region, without the region.
# This is the stable descriptor: it is what a rollback applies.
export_stable() {
  ak project export -f "$OUT/export.yaml" > /dev/null 2>&1
  SVC=$SERVICE REGION=$1 yq 'select(.resource == "Service" and .metadata.name == strenv(SVC)
    and ((.metadata.region // strenv(REGION)) == strenv(REGION))) | del(.metadata.region)' \
    "$OUT/export.yaml" > "$OUT/stable.yaml"
  test -s "$OUT/stable.yaml"
}

# Writes the service entry for the new version from the template in the repository.
render_new() {
  IMAGE=$1 VERSION=$2 envsubst '${IMAGE} ${VERSION}' < "$TEMPLATE" > "$OUT/new.yaml"
}

# apply <file> [region]: applies one service entry, regional if a region is given.
apply() {
  local file=$1 region=${2:-}
  if [ -n "$region" ]; then
    REGION=$region yq '.metadata.region = strenv(REGION)' "$file" > "$OUT/apply.yaml"
  else
    yq 'del(.metadata.region)' "$file" > "$OUT/apply.yaml"
  fi
  # Image names are not printed: the registry can be private.
  ak project apply -f "$OUT/apply.yaml" --dry-run 2>&1 | sed '/image:/d'
  ak project apply -f "$OUT/apply.yaml" 2>&1 | sed '/image:/d'
}

# wait_for <region> <image> <sync mode>: waits until the region runs the image and is Ready.
wait_for() {
  local region=$1 image=$2 mode=$3 s=""
  sleep 20
  for _ in $(seq 1 60); do
    s=$(state "$region" || true)
    if [ "$s" = "$image $mode Ready" ]; then echo "$region: Ready ($mode)"; return 0; fi
    sleep 10
  done
  echo "::error::$region did not reach '$mode Ready' with the expected image. Last status: ${s##* }"
  return 1
}

host() {
  ak routes list --region "$1" -o json |
    SVC=$SERVICE jq -r '[.[] | select(.metadata.name | startswith(env.SVC))][0].spec.host'
}

# smoke <region> [expected version]: 10 health calls, all must be UP (and match the version).
smoke() {
  local region=$1 expect=${2:-} h body ok=0
  h=$(host "$region"); echo "::add-mask::$h"
  for _ in $(seq 1 10); do
    body=$(curl -s -m 20 "https://$h/pulse/health" || true)
    if [ "$(jq -r .status <<<"$body" 2>/dev/null)" = "UP" ] &&
       { [ -z "$expect" ] || [ "$(jq -r .version <<<"$body")" = "$expect" ]; }; then ok=$((ok+1)); fi
    sleep 2
  done
  echo "$region: $ok of 10 health checks passed${expect:+ (version $expect)}"
  [ "$ok" -eq 10 ]
}

# summary: one line per region, for the job summary.
summary() {
  echo "| Region | Image tag | Mode | Status |"; echo "|---|---|---|---|"
  for r in $REGIONS; do
    read -r image mode status <<<"$(state "$r")"
    echo "| $r | ${image##*:} | $mode | $status |"
  done
}

cmd=$1; shift
case "$cmd" in
  preflight)
    # Fails if a canary is already in progress or a region is not Ready.
    first=""
    for r in $REGIONS; do
      read -r image mode status <<<"$(state "$r")"
      [ "$status" = "Ready" ] || { echo "::error::$r is not Ready"; exit 1; }
      first=${first:-$image}
      [ "$image" = "$first" ] || { echo "::error::Regions run different images. Finish the open canary first."; exit 1; }
    done
    summary ;;
  to-regional)
    # Step 1: make the service regional from the primary region, with no spec change.
    export_stable "$PRIMARY_REGION"
    stable=$(yq '.spec.image' "$OUT/stable.yaml")
    apply "$OUT/stable.yaml" "$PRIMARY_REGION"
    for r in $REGIONS; do wait_for "$r" "$stable" regional; done ;;
  canary)
    # Step 2: deploy the new version to the canary region only.
    render_new "$1" "$2"
    apply "$OUT/new.yaml" "$CANARY_REGION"
    wait_for "$CANARY_REGION" "$1" regional
    smoke "$CANARY_REGION" "$2" ;;
  verify)
    for r in $REGIONS; do
      if [ "$r" = "$CANARY_REGION" ]; then smoke "$r" "$1"; else smoke "$r"; fi
    done ;;
  promote)
    # Step 3a: make the service global again with the new version.
    render_new "$1" "$2"
    apply "$OUT/new.yaml"
    for r in $REGIONS; do wait_for "$r" "$1" global; smoke "$r" "$2"; done ;;
  rollback)
    # Step 3b: make the service global again with the version of the primary region.
    export_stable "$PRIMARY_REGION"
    stable=$(yq '.spec.image' "$OUT/stable.yaml")
    apply "$OUT/stable.yaml"
    for r in $REGIONS; do wait_for "$r" "$stable" global; smoke "$r"; done ;;
  summary) summary ;;
  *) echo "unknown command $cmd"; exit 2 ;;
esac
