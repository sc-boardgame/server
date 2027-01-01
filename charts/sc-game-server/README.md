# sc-game-server

One Helm release per running game. The chart renders a single-replica game server wrapping the
[`rulesEngine`](https://github.com/sc-boardgame/rulesEngine), exposed over HTTP + SSE on its own Route and journalled to a
PostgreSQL database it does not own.

It is instantiated by the `manager` (the lobby app), which creates one Argo CD `Application` per
game carrying this chart's values inline. Nothing here syncs anything; the chart is published
as an OCI artifact and the manager references it by version.

```
oci://ghcr.io/sc-boardgame/charts/sc-game-server
```

## What it renders

Into a pre-existing namespace (`sc-games`), all named after the release:

| Kind | Notes |
|---|---|
| `Deployment` | one replica, `Recreate`, every `SCBG_*` variable the server reads |
| `Service` | ClusterIP, **named** port `http` |
| `Route` | edge TLS, and the router SSE timeout annotation — see below |
| `ServiceAccount` | no API access, no mounted token |
| `Ingress` | only with `ingress.enabled`, for non-OpenShift clusters |
| `NetworkPolicy` | only with `networkPolicy.enabled`, off by default |

It deliberately does **not** create the namespace, the token `Secret`, the database, or the
database schema. See "What this chart does not do".

## Quick use

```sh
helm install game-9f3c1a2b oci://ghcr.io/sc-boardgame/charts/sc-game-server \
  --version 0.1.0 -n sc-games -f my-game.yaml
```

Only three values have no default:

```yaml
game:
  id: "9f3c1a2b-4d5e-6f70-8192-a3b4c5d6e7f8"   # uuid; SCBG_GAME_ID
  players: [player1, player2, player3]          # seat order IS turn order
tokens:
  existingSecret: game-9f3c1a2b-tokens          # created by the manager, before the release
```

The full reference is [`values.yaml`](values.yaml), which is commented per key.

**The manager does not install it this way, and does not use a values file at all.** It builds the
values inline as `spec.sources[0].helm.valuesObject` on one Argo CD `Application` per game — a
game's parameters live on its CR, and deleting the CR deletes the game (manager plan D3). The files
under [`ci/`](ci) mirror that output so CI can render it; they are **test fixtures, not deployment
inputs**, and are excluded from the packaged chart for that reason. See [`ci/README.md`](ci/README.md).

## Values → environment

| Value | Env | Notes |
|---|---|---|
| `game.id` | `SCBG_GAME_ID` | the container creates its `game` row at this id, then resumes it forever |
| `game.players` | `SCBG_PLAYERS` | comma-joined, **in order** |
| `game.seed` | `SCBG_SEED` | int64, quoted |
| `game.ruleset` | `SCBG_RULESET` | JSON |
| `tokens.existingSecret` | `SCBG_ADMIN_TOKEN`, `SCBG_SEAT_TOKENS` | two keys of one Secret |
| `database.*` | `SCBG_PERSISTENCE`, `SCBG_DB_URL`, `SCBG_DB_USER`, `SCBG_DB_PASSWORD`, `SCBG_DB_MIGRATE` | the JDBC URL is assembled from host/port/name |
| `cors.allowedOrigins` | `SCBG_CORS_ALLOWED_ORIGINS` | omitted entirely when empty ⇒ no CORS headers |
| `service.port` | `SCBG_PORT` | also the named port and every probe target |

## The five things that are load-bearing

Each of these fails *quietly* if it is changed — which is why they are defaults rather than
options, and why [`tests/golden/`](tests/golden) diffs the rendered output in CI.

1. **`haproxy.router.openshift.io/timeout: 1h` on the Route.** The OpenShift router's default
   server timeout is **30 seconds**. An SSE stream is an idle-for-minutes HTTP response, so without
   this annotation every event feed dies after 30s and the symptom looks exactly like a client bug.
   This is the cluster-side twin of the `proxy_read_timeout 1h;` that
   [`ui-browser/deploy/README.md`](https://github.com/sc-boardgame/ui-browser/blob/HEAD/deploy/README.md) already calls "the one hard
   requirement".

2. **The Service port is named `http` and the Route targets it by name.** A numeric `targetPort`
   against a Service that names its ports is the classic OpenShift 503 that looks like the app is
   down.

3. **`replicas: 1` (`0` while `suspended`) and `strategy: Recreate`.** One game has one authoritative
   writer. The journal's lease/epoch fencing means a second container *fences* the first, whose
   in-flight commands then fail with 409 — so a rolling update would fence the game mid-move.
   `replicaCount` is rejected by `values.schema.json` rather than ignored.

4. **`startupProbe`, not just liveness.** Resuming a long game folds its entire journal at boot,
   after Flyway `validate`. A liveness probe with an ordinary `initialDelaySeconds` kills a slow
   resume in a restart loop that looks like a crash.

5. **`terminationGracePeriodSeconds: 45`.** Shutdown drains commands already in flight before
   closing the pool, so a SIGTERM'd container leaves a consistent `last_seq` for its replacement.
   A 30-second default expiring mid-drain throws that away.

## Why the seat tokens are packed into one Secret key

`SCBG_SEAT_TOKENS` carries every seat's token in a single string:

```
player1=<token>,player2=<token>
```

Helm cannot assemble one environment variable out of N `Secret` keys, and the alternative — mounting
the Secret as files — was weighed and not chosen. So the manager writes **one** `seatTokens` key
rather than one `seatToken.<player>` key per seat. This is an amendment to the manager's original
contract (§1.3) and is recorded there.

Parsing splits on `,` into entries, then on each entry's **first** `=` only, so a base64 token
ending in `=` padding survives intact. A token may therefore contain `=` but never `,`.

The admin token stays a separate `secretKeyRef` (`adminToken`): it is a different audience from a
seat token, gated separately by the server, and it must never reach a browser.

**Seat tokens are not printed to the container log** when they were injected — whoever supplied them
already has them, and container logs are the wrong place for a bearer credential.

## What this chart does not do

| Thing | Who owns it |
|---|---|
| The `sc-games` namespace, its Argo RBAC and quota | the manager's M7 |
| `game-<id>-tokens` — created *before* the release, deleted *after* it | the manager |
| The PostgreSQL cluster (`games-db`, CNPG) | whoever deploys the namespace |
| **The database schema** | [`../../deploy/db-init/`](../../deploy/db-init) — see below |
| The Argo CD `Application` | the manager, one per game |

### The schema, specifically

Containers run Flyway `validate` and never `migrate` (`database.migrate: false`), because every game
shares one schema and a per-game migration is a per-game race. That leaves a real gap: **the first
game against an empty database fails `validate`.**

[`../../deploy/db-init/`](../../deploy/db-init) closes it — a one-shot `Job` running the same image
with `SCBG_DB_MIGRATE=true`, applied once per database. It is not a Helm hook in this chart on
purpose.

## Requirements on the image

This chart configures environment variables that a server image must actually read:
`SCBG_PLAYERS`, `SCBG_RULESET`, `SCBG_SEED`, `SCBG_SEAT_TOKENS`, `SCBG_CORS_ALLOWED_ORIGINS`.

An image built before those existed **ignores every one of them** and serves a hardcoded two-player
game with self-minted tokens — and it renders, starts, and goes Ready while doing so. There is no
runtime signal. Do not point `image.tag` at a build older than the commit that added them; the
packaged chart's `appVersion` already names a good image, which is why `image.tag` is optional.

## Security posture

- No `runAsUser`. The image declares `USER 10001`, but OpenShift's `restricted-v2` SCC assigns a UID
  from the namespace range and rejects a pinned one. The install tree is root-owned and
  world-readable, so an arbitrary assigned UID can read and execute it — **this chart needs no SCC
  binding**, unlike Gitea or Harbor. `values.schema.json` rejects `podSecurityContext.runAsUser`.
- `readOnlyRootFilesystem: true`, with one `emptyDir` at `/tmp` for the JVM.
- `automountServiceAccountToken: false`. The server never calls the Kubernetes API.
- `allowPrivilegeEscalation: false`, all capabilities dropped.

## Developing on the chart

```sh
helm lint charts/sc-game-server --strict -f charts/sc-game-server/ci/manager-values.yaml
bash charts/sc-game-server/tests/render.sh            # regenerate the golden renders
bash charts/sc-game-server/tests/render.sh --check    # what CI runs
```

`helm lint` on bare `values.yaml` **fails on purpose** — the three required values are placeholders
there and the schema rejects them. Always lint with one of the `ci/` files.

After changing a template, regenerate the golden renders and read the diff before committing it.
That diff is the review: it is the only place the load-bearing details above are visible as output
rather than as intent.

### Editing `values.yaml` does not fail CI

Worth stating outright, because it used to. The golden renders are built from
[`tests/baseline-values.yaml`](tests/baseline-values.yaml) — a frozen, generic stand-in — overlaid
with the `ci/` fixtures; `render.sh` renders a copy of the chart whose `values.yaml` *is* that
baseline, so the real defaults are not merely ignored, they are absent. Changing a default (a CORS
origin, a registry) therefore moves no golden.

That those defaults still **work** is checked where it belongs: `helm lint` renders the templates
with the real `values.yaml` under each `ci/` file, so a default that is broken or missing fails,
and one that is merely different does not.

| File | What it is | Moves the goldens? |
|---|---|---|
| `values.yaml` | the chart's real defaults | **no** — `render.sh` never reads it |
| `tests/baseline-values.yaml` | the frozen stand-in it renders against | yes |
| `ci/*.yaml` | one fixture per scenario | yes |

If a golden diff ever contradicts its fixture, regenerate — never hand-patch the golden. A golden
edited into agreement with nothing is worse than no golden at all.
