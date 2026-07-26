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
# WHAT IT DELIBERATELY DOES NOT SEE: ../values.yaml
# The `ci/` fixtures are overlays, and helm merges the chart's own values.yaml underneath one. That
# made every golden a function of the chart's defaults, so editing one — a new CORS origin, a
# different registry — failed this check and demanded a regeneration that reviewed nothing. It is
# also how a golden gets hand-patched into disagreeing with the fixture that produced it, which is
# strictly worse than having no golden at all.
#
# So each render happens against a COPY of the chart whose values.yaml is `tests/baseline-values.
# yaml`: a frozen, generic stand-in. The goldens move when a template, the schema or a fixture
# moves, and at no other time.
#
# That the REAL defaults still work is checked separately and better, by CI: `helm lint` and a
# render of ci/minimal-values.yaml against the actual chart, which fails when a default is broken
# or missing rather than when one is merely different.
#
# Run it with bash, not the login shell: zsh does not word-split unquoted variables and the loop
# below would silently process one item.
set -euo pipefail

CHART_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GOLDEN_DIR="$CHART_DIR/tests/golden"
CI_DIR="$CHART_DIR/ci"
BASELINE="$CHART_DIR/tests/baseline-values.yaml"

MODE="${1:-write}"
if [ "$MODE" = "--check" ]; then
  MODE="check"
elif [ "$MODE" != "write" ]; then
  echo "usage: $0 [--check]" >&2
  exit 2
fi

command -v helm >/dev/null || { echo "helm is not on PATH" >&2; exit 2; }
[ -f "$BASELINE" ] || { echo "missing $BASELINE" >&2; exit 2; }
mkdir -p "$GOLDEN_DIR"

# The chart under test: templates, Chart.yaml and the schema, with the baseline standing in for
# values.yaml. Copied rather than rendered in place because there is no `helm template` flag that
# says "ignore the chart's own values" — substituting the file is the only way to mean it.
CHART_UNDER_TEST="$(mktemp -d)"/sc-game-server
trap 'rm -rf "$(dirname "$CHART_UNDER_TEST")"' EXIT
mkdir -p "$CHART_UNDER_TEST"
cp "$CHART_DIR/Chart.yaml" "$CHART_UNDER_TEST/"
cp "$CHART_DIR/values.schema.json" "$CHART_UNDER_TEST/"
cp -R "$CHART_DIR/templates" "$CHART_UNDER_TEST/"
cp "$BASELINE" "$CHART_UNDER_TEST/values.yaml"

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

  # Lint the fixture against the schema before rendering it, on the same isolated chart — a `ci/`
  # fixture that no longer satisfies values.schema.json should say so in those words, rather than
  # as a confusing render failure.
  helm lint "$CHART_UNDER_TEST" --strict --values "$values" > /dev/null

  # --api-versions tells `helm template` the OpenShift Route API exists, so a chart rendered
  # off-cluster matches what Argo CD renders on it.
  helm template "$RELEASE" "$CHART_UNDER_TEST" \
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
