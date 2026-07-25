#!/usr/bin/env bash
# Golden-render harness for the sc-game-server chart.
#
#   tests/render.sh            regenerate tests/golden/*.yaml from ci/*.yaml
#   tests/render.sh --check    render and diff against the committed golden files (what CI runs)
#
# WHY THIS EXISTS
# `helm lint` proves the templates parse. It does not prove that the Route still carries the
# router's SSE timeout annotation, that the Service port is still named, that the strategy is
# still Recreate, or that SCBG_SEAT_TOKENS is still wired to the right Secret key. Every one of
# those is a well-meaning edit away from being dropped, and every one fails in production as
# something that does not look like a chart problem — an event stream that dies after thirty
# seconds, a 503 that looks like the app is down, a game fenced by its own rollout.
#
# A committed diff of the rendered output turns each of those into a failed build.
#
# Run it with bash, not the login shell: zsh does not word-split unquoted variables and the loop
# below would silently process one item.
set -euo pipefail

CHART_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GOLDEN_DIR="$CHART_DIR/tests/golden"
CI_DIR="$CHART_DIR/ci"

MODE="${1:-write}"
if [ "$MODE" = "--check" ]; then
  MODE="check"
elif [ "$MODE" != "write" ]; then
  echo "usage: $0 [--check]" >&2
  exit 2
fi

command -v helm >/dev/null || { echo "helm is not on PATH" >&2; exit 2; }
mkdir -p "$GOLDEN_DIR"

# A FIXED release name and namespace: the golden output must be a function of the chart and the
# values file only. Anything that varies per run (a timestamp, a random name) would make every
# diff meaningless.
RELEASE=game-9f3c1a2b
NAMESPACE=sc-games

status=0
for values in "$CI_DIR"/*.yaml; do
  name="$(basename "$values" .yaml)"
  golden="$GOLDEN_DIR/$name.yaml"
  rendered="$(mktemp)"

  # --api-versions tells `helm template` the OpenShift Route API exists, so a chart rendered
  # off-cluster matches what Argo CD renders on it.
  helm template "$RELEASE" "$CHART_DIR" \
    --namespace "$NAMESPACE" \
    --values "$values" \
    --api-versions route.openshift.io/v1 \
    > "$rendered"

  if [ "$MODE" = "write" ]; then
    mv "$rendered" "$golden"
    echo "wrote $golden"
  else
    if [ ! -f "$golden" ]; then
      echo "::error::no golden file for $name — run charts/sc-game-server/tests/render.sh and commit the result"
      rm -f "$rendered"
      status=1
      continue
    fi
    if diff -u "$golden" "$rendered" > /dev/null; then
      echo "ok   $name"
    else
      echo "::error::rendered output for '$name' differs from tests/golden/$name.yaml"
      echo "--- committed golden"
      echo "+++ rendered now"
      diff -u "$golden" "$rendered" || true
      status=1
    fi
    rm -f "$rendered"
  fi
done

if [ "$MODE" = "check" ] && [ "$status" -eq 0 ]; then
  echo "all golden renders match"
fi
exit "$status"
