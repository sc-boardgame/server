# `ci/` — test fixtures, not deployment inputs

**Nothing installs these files. Nothing reads them at runtime. They are not part of how a game
server gets deployed.**

They exist for one purpose: giving `helm lint` and `helm template` a complete set of values to
render, so CI can check the chart against committed golden output
([`../tests/golden/`](../tests/golden)). `ci/*-values.yaml` is the standard Helm chart-testing
convention for exactly this, which is why they live here and are named this way.

They are overlays on [`../tests/baseline-values.yaml`](../tests/baseline-values.yaml), **not** on
the chart's own `values.yaml` — `../tests/render.sh` substitutes the baseline for it, so editing a
real default never moves a golden. Keep deployment hostnames out of these files for the same
reason: they are the values that keep changing, and a fixture is meant to hold still.

## How a game server is actually deployed

The manager never writes or reads a values file. It builds the values **inline, in TypeScript**, as
`spec.sources[0].helm.valuesObject` on a per-game Argo CD `Application`
(`manager/server/lib/provisioner/argocd/application.ts`, `buildValues`). That was a deliberate
decision — the manager's plan D3:

> The cluster's standing GitOps convention — commit `values.yaml` to the shared config repo,
> reference it from a multi-source `Application` — is right for a handful of long-lived apps and
> wrong for a fleet of short-lived, parameterized ones. […] committing and reverting a file per game
> turns Git history into a churn log and makes deletion a two-system transaction.

So there is no file anywhere in the real path. A game's parameters live on its `Application` CR, and
deleting the CR deletes the game.

## The three fixtures

| File | What it is for |
|---|---|
| `manager-values.yaml` | **A mirror of `buildValues`' output**, kept byte-comparable to what the manager really emits. If the chart stops rendering this correctly, the manager is broken. Keep it in sync when `buildValues` changes — including what it deliberately *omits*. |
| `minimal-values.yaml` | Only the three values with no sensible default. Proves the claim in `contracts.md` §1.2 that "anything the manager does not set must have a working default in the chart" — a claim that is otherwise just hope. |
| `standalone-values.yaml` | No Route, no database, no CORS, plus an Ingress and a NetworkPolicy. Nothing here is a supported way to run a real game; it exists so a change that quietly makes the chart OpenShift-only, or the database non-optional, fails in CI rather than the next time someone tries it elsewhere. |

## Keeping `manager-values.yaml` honest

It is only worth having if it matches reality, and it is easy for it to drift into testing a case
that never happens. It already did once: it set `image.tag`, which the manager **deliberately never
sets** (the chart falls back to `.Chart.AppVersion` so a released chart already names its image), so
the fixture was exercising a path the manager does not use and skipping the one it depends on.

When `buildValues` changes, change this file, run `bash ../tests/render.sh`, and read the diff.
