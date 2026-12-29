# Deployment — the game-server Helm chart and its delivery pipeline

This is the **index and build order** for turning `server` from "an image you can `docker compose up`"
into "a versioned chart that a manager can instantiate one game at a time". It mirrors the
discipline of the sibling plans ([`../plan.md`](../plan.md),
[`../persistence/plan.md`](../persistence/plan.md)): risk-first, each phase ends with a checkable exit
criterion, and the load-bearing bets are proven before the easy surface area is filled in.

The consumer of everything here is [`manager`](../../../../manager). Its
[`contracts.md`](../../../../manager/docs/implementation/contracts.md) §1 **is** the requirements
document for the chart, and §2.1–§2.3 are the requirements for the server changes the chart needs to
have something to configure. Read that first; this plan says how it gets built and where it deviates.

> **The delivery pipeline has moved since.** `.github/workflows/packages.yml` publishes the image and
> the chart to ghcr.io on a tag; the Gitea mirror and the Harbor build described below (D1, E, F, §6)
> are gone.

---

## 1. Scope

**In scope — the deliverables of this plan:**

| # | Deliverable | Where |
|---|---|---|
| A | The `sc-game-server` Helm chart | `server/charts/sc-game-server/` |
| B | Env-driven game provisioning (`SCBG_PLAYERS`/`SCBG_SEED`/`SCBG_RULESET`) | `server/src/main/java/...` |
| C | Injected seat tokens (`SCBG_SEAT_TOKENS`) | `server/src/main/java/...` |
| D | CORS on `/api/*` (`SCBG_CORS_ALLOWED_ORIGINS`) | `server/src/main/java/...` |
| E | GitHub → Gitea mirror | `server/.github/workflows/` |
| F | Gitea → Harbor build & publish (image **and** chart) | `server/.gitea/workflows/` |
| G | The one-shot schema-migration Job + runbook | `server/deploy/db-init/` |

B, C and D are items **X3 and X4** in the manager's dependency table
([`plan.md`](../../../../manager/docs/implementation/plan.md) §7). They are in scope here because a
chart whose values are wired to environment variables nothing reads is a chart that provisions
cleanly and serves the wrong game — the worst available failure mode.

**Explicitly out of scope:**

- **Deploying PostgreSQL.** The chart connects to a database that already exists; it never creates
  one. On the cluster that is a CNPG `Cluster` (`games-db` in `sc-games`), owned by whoever deploys
  the namespace, not by this chart and not by this plan. The `docker-compose.yml` Postgres service is
  the *dev* story and stays exactly as it is.
- **Creating the Argo CD `Application`.** The manager creates and deletes one per game
  ([`contracts.md`](../../../../manager/docs/implementation/contracts.md) §4). Nothing in this plan
  commits an `Application`, touches the `gitea_admin/gitops` repo, or syncs anything with Argo CD.
  The pipeline's last act is `helm push`.
- **The `sc-games` namespace, its `argocd-admin` RoleBinding, its SCC binding and its
  `ResourceQuota`.** Namespace-scoped, created once, owned by the manager's M7.
- **The token `Secret`.** The manager mints and owns `game-<id>-tokens`; the chart only names it.
- **`ui-browser` / `ui-console` / `manager` images.** Different repos, same pipeline pattern, not
  this plan.

---

## 2. Decisions

**D1 — The chart ships as an OCI artifact in Harbor, versioned, and is never synced from git.**
`oci://ghcr.io/sc-boardgame/charts/sc-game-server`, `targetRevision: <semver>`. The
cluster's standing convention (commit `values.yaml` to `gitea_admin/gitops`, reference it from a
multi-source `Application`) is right for a handful of long-lived apps and wrong for a fleet of
short-lived parameterised ones — the manager's D3 already recorded that, and an OCI chart is the
other half of it: the chart is an immutable versioned artifact, the per-game parameters are
`valuesObject` on the CR, and *nothing about creating a game touches git*.

**D2 — Names derive from the Helm release, not from `game.id`.**
The manager sets `releaseName: game-<shortId>` and `game.id: <full uuid>`. Templates use the standard
`sc-game-server.fullname` helper. This keeps the chart usable by hand (`helm install foo ...` works)
and means a name and its resources cannot disagree. `game.id` remains a *value* — it is what
`SCBG_GAME_ID` carries and what the `sc-boardgame.io/game-id` label records — but it is never a name.

**D3 — Seat tokens travel as one packed environment variable, `SCBG_SEAT_TOKENS`.**
Format `player1=<token>,player2=<token>`. Helm cannot assemble one env var from N `Secret` keys, so
the alternative was a file mount. The env form was chosen deliberately; the cost is a **required
amendment to [`contracts.md`](../../../../manager/docs/implementation/contracts.md) §1.3**: the
manager must write a single `seatTokens` key into `game-<id>-tokens` rather than one
`seatToken.<player>` key per seat. See §7.

Parsing rule, stated because it is the kind of thing that breaks quietly: split on `,` into entries,
then split each entry on its **first** `=` only. That makes padded base64 (`…==`) safe. A token may
not contain a comma; the manager should mint URL-safe base64, the same shape `InMemorySeats` already
produces.

**D4 — `SCBG_ADMIN_TOKEN` stays a `secretKeyRef`, not part of the packed variable.**
It already works against today's image with zero server changes, it is a different audience from a
seat token (`AdminHandlers` gates it separately and deliberately), and keeping it separate means the
chart's admin path is verifiable before B/C land.

**D5 — One `GameConfig` record read from the environment, feeding both persistence modes.**
Modelled exactly on `PersistenceConfig`: a `fromMap(Map)` test seam because a JVM cannot portably
mutate its own environment, a `fromEnvironment()` production entry point, and defaults that are
**byte-for-byte today's behaviour** when every variable is absent — `Bootstrap.twoPlayerBaseGame`, a
`System.nanoTime()` seed, minted tokens, no CORS headers. `./gradlew run` and the existing 190 tests
must not notice this plan happened.

**D6 — `SCBG_GAME_ID` becomes create-or-resume, not resume-only.**
Today `startWithPostgres` treats a present `SCBG_GAME_ID` as "resume", and `registry.acquire` returns
empty for an id with no row — so a manager that generates an id and hands it to a fresh container
gets a server that refuses to start. The new rule:

| `SCBG_GAME_ID` | row exists | behaviour |
|---|---|---|
| absent | — | provision fresh with a generated id (today's Compose path, unchanged) |
| present | no | **create the row at that id** from `SCBG_PLAYERS`/`SEED`/`RULESET`, then acquire |
| present | yes | resume it; **fail fast if the row's roster/ruleset disagree with the env** |

That last row is the important one. A container resuming a game whose seats differ from what its
configuration claims is manager/database drift, and it must be a loud startup failure rather than a
game that quietly serves the wrong roster. This is the "container self-provisions its `game` row"
path [`contracts.md`](../../../../manager/docs/implementation/contracts.md) §2.4 already prefers.

**D7 — CORS is Javalin's bundled `CorsPlugin`, path-scoped, `allowCredentials: false`.**
Javalin 7.2.2 ships `io.javalin.plugin.bundled.CorsPlugin` with per-rule `path`, `allowHost`,
`maxAge` and `exposeHeader` — verified against the resolved jar, not assumed. One rule scoped to
`/api/*`, so `/admin/*` never gets a CORS header and the admin token never becomes reachable from a
browser. `allowCredentials` stays **false**: the API is credentialed by an `Authorization` header,
not by cookies, so credentialed-mode is unnecessary and would forbid the wildcard fallback we also
do not want. Unset/empty `SCBG_CORS_ALLOWED_ORIGINS` ⇒ the plugin is never installed ⇒ today's
behaviour exactly.

**D8 — The chart pins `strategy: Recreate` and `replicas: 1`, not as a default but as a fact.**
A `RollingUpdate` briefly runs two pods for one game. The Postgres journal's lease/epoch fencing
*handles* that correctly — the new container fences the old, which then 409s — but "handles" means
"the old pod's in-flight commands are rejected". One game, one writer, no overlap. `replicas` is not
exposed as a value at all; exposing a knob whose only other setting is "corrupt the game" is worse
than not having it.

**D9 — The pipeline publishes the chart on tags only.**
Pushes to `master` build and push an image tagged `<sha8>` (so a broken build is caught on every
commit). A git tag `vX.Y.Z` additionally packages the chart at version `X.Y.Z` with
`appVersion = X.Y.Z-<sha8>` and pushes it. The chart's `image.tag` defaults to `.Chart.AppVersion`,
so a released chart already knows which image it belongs to and the manager does not have to pass an
image tag at all. A registry full of per-commit chart versions is a registry nobody can choose from.

---

## 3. The end-to-end picture

```
  developer ──push──► GitHub  sc-boardgame/server        (source of truth)
                        │
                        │  .github/workflows/push-to-gitea.yml   (mirror, one-way, no force)
                        ▼
                     Gitea  gitea_admin/server
                        │
                        │  .gitea/workflows/build-publish.yml
                        │    ├─ read .engine-ref ──checkout──► gitea_admin/rulesEngine @ that ref
                        │    ├─ kaniko  ──────────────────────► harbor/sc-boardgame/server:<tag>
                        │    └─ helm package + push (on tag) ─► harbor/sc-boardgame/sc-game-server:<ver>
                        ▼
                     Harbor  registry.example.com
                        │
                        │  (this plan stops here)
                        ▼
   manager ──creates──► Argo CD Application ──syncs──► Deployment + Service + Route + SA
                                                          in namespace sc-games
```

---

## 4. The chart

### 4.1 Layout

```
server/charts/sc-game-server/
  Chart.yaml
  values.yaml
  values.schema.json          # the manager generates values programmatically — validate them
  README.md                   # the values reference; the doc handed to a chart consumer
  templates/
    _helpers.tpl
    deployment.yaml
    service.yaml
    route.yaml
    serviceaccount.yaml
    networkpolicy.yaml        # optional, off by default
    NOTES.txt
  ci/                         # value files `helm template` is exercised against in CI
    default-values.yaml       # nothing set beyond the required minimum
    manager-values.yaml       # verbatim what contracts.md §1.2 says the manager sends
    no-route-values.yaml      # route.enabled=false, cors disabled, memory persistence
  tests/
    golden/                   # committed `helm template` output, diffed in CI
    baseline-values.yaml      # frozen stand-in for values.yaml, so a default edit moves no golden
    render.sh                 # regenerate + diff
```

### 4.2 Values → environment

The whole point of the chart is this table. Left column is the value, right column is what the
container actually sees.

| Value | Container env | Notes |
|---|---|---|
| `service.port` (7070) | `SCBG_PORT` | also the named port `http` and every probe's target |
| `game.id` | `SCBG_GAME_ID` | uuid; also the `sc-boardgame.io/game-id` label |
| `game.players` | `SCBG_PLAYERS` | `join ","` — `player1,player2` |
| `game.seed` | `SCBG_SEED` | int64, quoted (a bare large int in YAML is a float hazard) |
| `game.ruleset` | `SCBG_RULESET` | `toJson` — `{"broodWar":false,"variants":[]}` |
| `tokens.existingSecret` | `SCBG_ADMIN_TOKEN` | `secretKeyRef`, key `adminToken` |
| `tokens.existingSecret` | `SCBG_SEAT_TOKENS` | `secretKeyRef`, key `seatTokens` (D3) |
| `database.enabled` | `SCBG_PERSISTENCE` | `postgres` when true, `memory` when false |
| `database.{host,port,name}` | `SCBG_DB_URL` | assembled into `jdbc:postgresql://host:port/name` |
| `database.existingSecret` | `SCBG_DB_USER` / `SCBG_DB_PASSWORD` | CNPG's `<cluster>-app`, keys `username`/`password` |
| `database.migrate` (false) | `SCBG_DB_MIGRATE` | containers validate; §4.5 owns migration |
| `cors.allowedOrigins` | `SCBG_CORS_ALLOWED_ORIGINS` | `join ","`; empty ⇒ variable omitted entirely |

`database.enabled: false` exists so the chart can render a throwaway in-memory game — useful for
smoke-testing the chart on a cluster before `games-db` exists, and for a CI `helm template` case that
does not need a database at all. It is not the deployment mode.

### 4.3 The details that are load-bearing

These are the ones that fail *quietly* if they are wrong, which is why they are written down before
anything is built rather than discovered against the cluster.

- **`haproxy.router.openshift.io/timeout: 1h` on the Route.** The OpenShift router's default server
  timeout is 30 seconds. An SSE stream is an idle-for-minutes HTTP response; without this annotation
  every event feed dies after 30s and looks exactly like a client bug. This is the cluster-side
  equivalent of the `proxy_read_timeout 1h;` that
  [`ui-browser/deploy/README.md`](../../../../ui-browser/deploy/README.md) already calls "the one hard
  requirement", and it is a chart **default**, not an option.
- **The `Service` port is named `http` and the `Route` targets it by name.** A numeric `targetPort`
  on an OpenShift Route is the classic silent 503 — it is in the cluster runbook's troubleshooting
  section for a reason.
- **`startupProbe`, not just liveness.** Resuming a long game folds its whole journal at boot, and
  Flyway `validate` runs before that. A liveness probe with an ordinary `initialDelaySeconds` will
  kill a slow resume in a restart loop that looks like a crash. `startupProbe` with a generous
  `failureThreshold` gates the other two.
- **`terminationGracePeriodSeconds: 45`.** `Running.stop()` deliberately drains commands already in
  flight (`awaitTermination`) before closing the pool, so a SIGTERM'd container leaves a consistent
  `last_seq`. A 30-second default that expires mid-drain throws that away.
- **`podSecurityContext.runAsNonRoot: true`, and no `runAsUser`.** The image pins `USER 10001`, but
  under OpenShift's `restricted-v2` SCC the namespace's assigned UID range wins. The install tree is
  copied root-owned and world-readable (mode 755), so an arbitrary assigned UID can read and execute
  it — meaning **`restricted-v2` should be sufficient and no `nonroot-v2` binding should be needed**.
  That is a claim to *verify on the cluster* (G5), not to assume; if it turns out wrong, the fix is a
  namespace-level SCC binding owned by the manager's M7, not a chart change.
- **`SCBG_SEED` is quoted in the template.** `game.seed: 4242` round-trips fine; a real int64 near the
  limit does not survive YAML→JSON→YAML as a number.

### 4.4 `values.schema.json`

The manager builds `valuesObject` programmatically from database rows. A typo there produces a
release that renders and then misbehaves. The schema makes it render-time-fatal instead: `game.id`
must be a uuid, `game.players` a non-empty unique array of strings, `game.seed` an integer,
`tokens.existingSecret` required and non-empty whenever `database.enabled` is true, `cors.enabled`
implies a non-empty `cors.allowedOrigins`. Cheap, and it converts the manager's most likely bug class
into an Argo sync error with a message.

### 4.5 Migration is not the chart's job — but somebody's

[`contracts.md`](../../../../manager/docs/implementation/contracts.md) §1.1 says the chart must not
run migrations, and §1.2 sets `database.migrate: false` so containers run Flyway `validate`. Correct,
and it leaves a hole: **the very first game against an empty `games-db` fails `validate`** because
nothing ever created the schema.

Deliverable G closes it without violating the contract: a standalone `Job` manifest at
`server/deploy/db-init/`, running the *same image* with `SCBG_DB_MIGRATE=true` and no game
configuration, plus a runbook entry. It is applied once per database, by a human or by the manager's
M7 — deliberately not a Helm hook in the game chart, because a per-game hook is a per-game race to
migrate the shared schema.

---

## 5. The server-side work (B, C, D)

Small, additive, and shaped so that every existing test keeps passing untouched.

**New — `bootstrap/GameConfig.java`.** `fromMap(Map<String,String>)` / `fromEnvironment()`, following
`PersistenceConfig` exactly. Holds `Optional<List<PlayerId>> players`, `OptionalLong seed`,
`Optional<Ruleset> ruleset`, `Optional<Map<PlayerId,String>> seatTokens`, `List<String>
corsAllowedOrigins`. Ruleset parsing reuses `codec.RulesetCodec.decode` on the parsed JSON — the same
decoder `POST /admin/bootstrap` uses, so the env form and the HTTP form cannot drift. Every field
absent ⇒ a config that reproduces today's behaviour.

**New — `auth/InjectedSeats.java`.** A second `Seats` implementation beside `InMemorySeats`, built
from the parsed `SCBG_SEAT_TOKENS` map. Fails fast when the token roster and the game roster
disagree in either direction, naming the offending seats. No handler changes — this is precisely the
swap the `Seats` interface exists for.

**Changed — `bootstrap/Bootstrap.java`.** Add `fromConfig(List<PlayerId>, Ruleset, long)` beside
`twoPlayerBaseGame(long)`; keep the latter, since it is what every existing test and the no-config
path call.

**Changed — `ServerMain`.** Read `GameConfig` once at startup; thread it through `startInMemory` and
`startWithPostgres`; implement D6's create-or-resume; install the CORS plugin in `wire()` when
origins are configured; and **stop printing seat tokens when they were injected** (per
[`contracts.md`](../../../../manager/docs/implementation/contracts.md) §2.2 — container logs are the
wrong place for a bearer credential the manager already holds). Tokens the server minted itself
still print, because that is the only channel `./gradlew run` has.

**Changed — `persistence/GameRegistry`.** One overload, `create(UUID, Journal.Seed, int, BuildInfo)`,
so a manager-supplied id can be inserted rather than generated. Plus a roster/ruleset comparison used
by D6's fail-fast.

**Tests.** `GameConfigTest` (parsing, the first-`=` rule, malformed input, roster mismatch),
`InjectedSeatsTest`, a `CorsTest` asserting a preflight is answered on `/api/commands`, that
`/api/events` carries the headers too, and that `/admin/bootstrap` carries **none**, an env-driven
three-player provisioning test, and Postgres cases for each row of D6's table. Plus the existing
`MemoryModeUnchangedTest` discipline: a test that an empty environment produces byte-for-byte the
pre-plan wiring.

---

## 6. The pipeline

### 6.1 `.github/workflows/push-to-gitea.yml`

A copy of [`501st-System`](../../../../../501st-System/.github/workflows/push-to-gitea.yml)'s mirror,
with `REPO_PATH: gitea_admin/server`. Same properties, and they are the right ones: one-way, never
force-pushes, and guarded by `if: github.server_url == 'https://github.com'` so that Gitea — which
also executes `.github/workflows/` — does not mirror the repo to itself.

Needs GitHub repo config: variable `GITEA_HOST` (the **publicly reachable** Gitea host, since
GitHub-hosted runners must reach it) and secret `GITEA_TOKEN` with `write:repository`.

### 6.2 The two-repo build context

This is the one genuinely novel problem, and it is worth stating plainly: **`server/Dockerfile`
cannot be built from the `server` repo alone.** `settings.gradle.kts` finds the engine by walking up
from its own root looking for an ancestor containing `rulesEngine/`, and the Dockerfile `COPY`s
`rulesEngine/src` and `rulesEngine/.git`. In this checkout that ancestor is `sc-boardgame/`, which is
not a git repository. In CI it has to be *constructed*:

```
$WORKSPACE/
  server/        <- actions/checkout, path: server, fetch-depth: 0
  rulesEngine/   <- actions/checkout, repository: gitea_admin/rulesEngine,
                     ref: $(cat server/.engine-ref), path: rulesEngine
```

and kaniko's `--context` is `$WORKSPACE`, `--dockerfile` is `$WORKSPACE/server/Dockerfile`.

**`server/.engine-ref`** is the pin: a one-line file holding a `rulesEngine` branch, tag or SHA. The
workflow reads it in a dedicated step and echoes the resolved ref into the job summary, so every
build record answers "which engine was this?" without archaeology. Bumping the engine is a one-line,
reviewable diff in the `server` repo. Initial contents: `main`.

Two consequences to record:

- **`rulesEngine` must also be mirrored to Gitea** — one more `.github/workflows/push-to-gitea.yml`,
  in the `rulesEngine` repo, `REPO_PATH: gitea_admin/rulesEngine`. That is a file in a repo this plan
  otherwise does not touch; it is listed in §8 as a prerequisite rather than smuggled in.
- **kaniko does not read `Dockerfile.dockerignore`.** That file is a BuildKit-only, per-Dockerfile
  convention; kaniko only honours a context-root `.dockerignore`. Harmless here — every `COPY` in the
  Dockerfile names an explicit path, and a CI checkout has no `build/` or `.gradle/` to exclude — but
  it means the file is inert in CI and nobody should later "fix" a CI problem by editing it.

### 6.3 `.gitea/workflows/build-publish.yml`

Modelled on 501st's `build-deploy.yml`, minus its deploy job (D1: nothing here touches git or Argo).

```
on:  push: { branches: [master], tags: ["*"] }

job build-image
  1. checkout server (path: server, fetch-depth: 0)   # .git is needed by generateBuildInfo
  2. resolve engine ref from server/.engine-ref
  3. checkout rulesEngine at that ref (path: rulesEngine, fetch-depth: 0)
  4. compute TAG:  tag build -> "<tag>-<sha8>";  master build -> "<sha8>"
  5. write Harbor auth + CA for kaniko
  6. kaniko --context $WORKSPACE
            --dockerfile $WORKSPACE/server/Dockerfile
            --destination registry.example.com/sc-boardgame/server:$TAG
            --registry-certificate registry.example.com=$WORKSPACE/harbor-ca.crt

job chart-lint        (always, needs nothing)
  helm lint + helm template over charts/sc-game-server/ci/*.yaml + golden diff

job publish-chart     (needs: [build-image, chart-lint];  if: github.ref_type == 'tag')
  helm package charts/sc-game-server --version ${TAG#v} --app-version $IMAGE_TAG
  helm registry login registry.example.com --ca-file harbor-ca.crt
  helm push sc-game-server-*.tgz oci://registry.example.com/sc-boardgame
```

`chart-lint` runs on every push and gates the publish — the chart is the artifact a fleet of games
depends on, so a broken template must never reach Harbor.

Gitea secrets required (repo or org level): `HARBOR_USERNAME`, `HARBOR_PASSWORD`, `HARBOR_CA`. The
same three 501st already uses; a Harbor robot account scoped to the `sc-boardgame` project is the
right credential, not `admin`.

---

## 7. Contract amendments to write back

Two edits to `manager/docs/implementation/contracts.md`, made as part of G2 so the manager is never
built against a contract this plan already broke:

1. **§1.3** — the token `Secret` carries `adminToken` and a single packed `seatTokens` key
   (`player1=<tok>,player2=<tok>`), not one `seatToken.<player>` key per seat. Per D3, with the
   first-`=` parsing rule and the no-comma constraint spelled out.
2. **§2.2** — record that the environment form was chosen over the file form, and that injected
   tokens are not printed at startup.

Worth flagging to the manager side but *not* a contract change: §1.2's `image.tag` becomes optional
(D9 — the packaged chart's `appVersion` already names its image), and §2.4's "the manager does not
need to pre-insert the `game` row" is now actively implemented by D6 rather than merely preferred.

---

## 8. Prerequisites — things outside this repo that must exist

| # | Prerequisite | Owner | Needed by |
|---|---|---|---|
| P1 | Harbor project `sc-boardgame` + robot account with push on it | cluster | G1 |
| P2 | Gitea repo `gitea_admin/server`, empty, and `gitea_admin/rulesEngine` | cluster | G1 |
| P3 | `rulesEngine`'s own `push-to-gitea.yml` mirror workflow | `rulesEngine` repo | G1 |
| P4 | GitHub var `GITEA_HOST` + secret `GITEA_TOKEN` on `sc-boardgame/server` | GitHub | G1 |
| P5 | Gitea secrets `HARBOR_USERNAME` / `HARBOR_PASSWORD` / `HARBOR_CA` | Gitea | G1 |
| P6 | A Gitea Actions runner that can run kaniko (i.e. has a Docker socket) | cluster | G1 |
| P7 | `sc-games` namespace + `games-db` CNPG cluster, for the G5 cluster smoke test only | manager M7 | G5 |

P1–P6 gate the pipeline. P7 gates only the final on-cluster verification — everything up to and
including a packaged, linted, pushed chart is provable without it.

---

## 9. Phases

Ordered risk-first: the two-repo build context and the runner's kaniko capability are the unknowns,
so they get proven first, on the smallest possible thing.

| Phase | Title | Depends on | Goal |
|---|---|---|---|
| **G0** | The engine pin & mirror | — | `.engine-ref`, both mirror workflows, `gitea_admin/server` receiving pushes. |
| **G1** | The image pipeline | G0, P1–P6 | A `sc-boardgame/server:<sha8>` in Harbor, built by the Gitea runner from a two-repo context. |
| **G2** | Env-driven provisioning & injected tokens | — | B + C + the contract amendments; `./gradlew build` still green, plus new tests. |
| **G3** | CORS | G2 | D; preflight on `/api/*`, nothing on `/admin/*`, headers on the SSE path. |
| **G4** | The chart | G2, G3 | A, rendering the full values contract; `helm lint` + golden templates in CI; `helm install --dry-run` clean. |
| **G5** | Publish & verify | G1, G4, P7 | Chart pushed to Harbor on a tag; G, the db-init Job; one real game on the cluster, played through. |

**Exit criterion for the whole plan:** tag `server` at `v0.1.0`; the Gitea pipeline builds
`registry.example.com/sc-boardgame/server:0.1.0-<sha8>` and pushes
`oci://ghcr.io/sc-boardgame/charts/sc-game-server:0.1.0`; a hand-written Argo CD
`Application` carrying exactly the `valuesObject` from
[`contracts.md`](../../../../manager/docs/implementation/contracts.md) §4 brings up a three-player
game in `sc-games`; `curl https://game-xxxx.apps.example.com/api/meta` reports that roster; a seat
token the *manager* minted authenticates a command; an SSE stream stays open past the 30-second
router default; and `oc delete application` leaves nothing behind. (Creating that `Application` by
hand is the verification step, not the shipped mechanism — the manager owns it in production.)

### Per-phase detail

**G0 — the engine pin & mirror.** Add `server/.engine-ref` (`main`) and
`server/.github/workflows/push-to-gitea.yml`; add the same mirror workflow to `rulesEngine`. Exit: a
push to `master` on GitHub appears on `gitea_admin/server` within a minute, and the mirror job is
skipped (not failed) when Gitea re-executes it.

**G1 — the image pipeline.** `.gitea/workflows/build-publish.yml`, `build-image` job only. Exit:
`sc-boardgame/server:<sha8>` is pullable from Harbor, and `docker run` of it against a throwaway
Postgres reaches `/api/health` 200. This phase is where P6 either holds or forces a rethink (a
runner without a Docker socket means buildah-in-pod or an OpenShift `BuildConfig` instead of kaniko —
a substitution at this step only, nothing downstream changes).

**G2 — env-driven provisioning & injected tokens.** §5's B and C, plus §7's contract edits. Exit:
`./gradlew build` green with the new tests; a container started with `SCBG_PLAYERS=a,b,c` +
`SCBG_SEAT_TOKENS` serves that roster and authenticates those tokens; an empty environment is
provably unchanged.

**G3 — CORS.** §5's D. Exit: `curl -X OPTIONS -H 'Origin: https://play.apps.example.com' -H
'Access-Control-Request-Headers: authorization'` gets the allow headers on `/api/commands` and
`/api/events`, and nothing on `/admin/bootstrap`.

**G4 — the chart.** §4 in full, plus the `chart-lint` job. Exit: `helm template` against all three
`ci/` value files matches the golden output; `helm install --dry-run --debug` against the real
cluster is clean; `values.schema.json` rejects a values file missing `tokens.existingSecret`.

**G5 — publish & verify.** The `publish-chart` job, the db-init Job (G), the chart README, and the
end-to-end run described in the exit criterion. Every correction the cluster forces gets written into
an **"As implemented"** note at the bottom of this file — the convention the sibling plans use, and
the reason their build-context and BuildKit footnotes exist at all.

---

## 10. Risks

| Risk | Impact | Handling |
|---|---|---|
| Gitea runner cannot run kaniko (P6) | G1 blocked | Fall back to buildah-in-pod or an OpenShift `BuildConfig`; only G1's build step changes |
| Full Gradle build of engine + server inside kaniko is slow (no daemon, cold cache each run) | Long CI, possible timeouts | Measure in G1; if painful, a persistent Gradle cache volume on the runner, or a prebuilt `-jdk` base with warmed dependencies |
| Harbor's route cert is signed by an internal CA | kaniko and `helm push` both fail TLS | `HARBOR_CA` secret, passed as `--registry-certificate` and `--ca-file`; never `--insecure` |
| `restricted-v2` rejects the image after all | Pods will not schedule in `sc-games` | Verify in G5; fix is a namespace `nonroot-v2` binding in the manager's M7, not a chart change |
| Router timeout annotation missing or overridden | SSE dies at 30s, looks like a client bug | Chart default, asserted in the golden templates, exercised in G5's end-to-end run |
| The engine pin drifts far behind `main` | Server builds against a stale engine | The pin is a visible one-line file; the drift-alarm contract test already flags new `Command`/`Event` variants |

---

## 11. Implementation status

| Phase | Status | Shipped |
|---|:---:|---|
| G0 | ✅ | `.engine-ref`; `push-to-gitea.yml` in `server` **and** `rulesEngine`. |
| G1 | ✅ | `.gitea/workflows/build-publish.yml`: two-repo checkout driven by `.engine-ref`, kaniko → Harbor. **Not yet executed by the runner** — see below. |
| G2 | ✅ | `bootstrap.GameConfig`, `auth.InjectedSeats`, `Bootstrap.fromConfig`, create-or-resume + roster drift guard, `GameRegistry.create(UUID, …)`. 43 new tests. |
| G3 | ✅ | Javalin `CorsPlugin` scoped to `/api/*`; `SseChannel` preflight bug found and fixed. 9 tests. |
| G4 | ✅ | `charts/sc-game-server` with `values.schema.json`, three `ci/` cases, golden renders. |
| G5 | ✅ | `publish-chart` job, `deploy/db-init/` + `SchemaMigrator` (3 tests), chart README, contract amendments. Verified end to end on `api.example.com` — see §13. |

---

## 12. As implemented

Corrections and discoveries, recorded here because the reasoning is worth more than the outcome.

**1. A CORS preflight cannot be authenticated — and the SSE path was authenticating it.**
`SseChannel.register` installed a `before` filter demanding a bearer token on `/api/events`. A
browser's `OPTIONS` preflight carries no credentials *by specification*, so the filter 401'd every
preflight and the event stream could never start cross-origin. Javalin registers plugin handlers
after the routes declared in `Javalin.create`, so the auth filter ran ahead of the CORS plugin and
won. This is precisely the failure [`contracts.md`](../../../../manager/docs/implementation/contracts.md)
§2.3 predicted in the abstract — "it fails in a way that looks like the stream just never starts" —
and it was found by a test asserting the preflight, not by reading the code. The filter now skips
`OPTIONS`; nothing is exposed, because an `OPTIONS` never reaches the handler.

**2. `SCBG_GAME_ID` was resume-only, which broke the manager's only flow.**
`GameRegistry.acquire` returns empty for an id with no row, so a container handed a freshly generated
uuid refused to start with a message about a game that "cannot be acquired". Every game the manager
would ever create went down that path. Now: absent id ⇒ mint one; present id with no row ⇒ create the
row from the container's own configuration; present id with a row ⇒ resume, and **fail loudly if the
row's roster contradicts the configuration** rather than serving the stored one silently. §5's D6.

**3. Nothing owned the shared schema.**
Games run Flyway `validate` by contract, so the first game against an empty database fails at startup
with an error that says nothing about a missing step. Closed by `deploy/db-init/`. The first draft of
that `Job` was wrong in an instructive way: it ran the image's normal entrypoint, which starts Javalin
and **blocks forever**, so the Job would have hung rather than migrated. It needed a real
migrate-and-exit entry point — `persistence.SchemaMigrator`, which also refuses to run unless
`SCBG_DB_MIGRATE=true`, so a misconfigured Job fails instead of going green having done nothing.

**4. `helm lint` on bare `values.yaml` fails, and that is correct.**
`game.id`, `game.players` and `tokens.existingSecret` have no sensible defaults, so `values.yaml`
carries placeholders that `values.schema.json` rightly rejects. The lint job therefore runs once per
`ci/` values file. Worth knowing before someone "fixes" it by weakening the schema.

**5. Gitea reserves the `GITEA_` secret-name prefix.**
The API rejects creating an Actions secret called `GITEA_TOKEN` outright. The sibling-checkout
credential is `SIBLING_REPO_TOKEN`. (`ui-browser`'s workflow references `secrets.GITEA_TOKEN` for the
same purpose and will hit this on its first run.)

**6. kaniko ignores `Dockerfile.dockerignore`.**
That is a BuildKit-only, per-Dockerfile convention; kaniko reads only a context-root `.dockerignore`.
The build job copies ours to the root, which works unchanged because it was already written against
this exact two-directory layout (deny `/*`, re-include `/server` and `/rulesEngine`).

**7. `restricted-v2` is sufficient — no SCC binding needed.**
The image declares `USER 10001`, but the install tree is copied root-owned and world-readable, so an
arbitrary UID assigned from the namespace range can read and execute it. This is the claim §4.3 flagged
for verification; it is confirmed by rendering and server-side dry-run, and remains to be confirmed by
a running pod in G5's outstanding cluster run.

**8. The db-init `Job` had no `imagePullSecrets`.**
Found by running it: the Harbor project is private, so the pod sat in `ImagePullBackOff` and the Job
never completed — surfacing only as an `oc wait` timeout, with the actual reason three `oc describe`
levels down. The game chart got its pull secret from `values.yaml`; the standalone Job had nothing.
Fixed, and the namespace prerequisite is now stated in its README.

---

## 13. Verified on the cluster

Run against `api.example.com` in a throwaway `scbg-verify` namespace (deliberately not `sc-games`,
which the manager's M7 owns), with a real CNPG `games-db` and an image built from this working tree.
Every resource was deleted afterwards.

| Claim | Result |
|---|---|
| The image builds from the two-repo context | ✅ 463 MB, `docker build -f server/Dockerfile .` from the parent |
| The chart installs and rolls out | ✅ `helm install` → `rollout status` clean |
| **`restricted-v2` is sufficient — no SCC binding** | ✅ pod annotated `openshift.io/scc: restricted-v2`; §4.3's open claim is now settled |
| The image's pinned UID is overridden and still works | ✅ `uid=1000850000 gid=0`, not the image's 10001 |
| A fresh `SCBG_GAME_ID` self-provisions its `game` row | ✅ `/api/meta` reports the configured roster and id |
| Injected seat tokens authenticate through the Route | ✅ supplied token 200, bogus token 401 |
| Seat tokens are **not** printed to the container log | ✅ "injected via SCBG_SEAT_TOKENS — not printed" |
| CORS on `/api/events`, echoing the allowed origin | ✅ incl. `expose-headers: Last-Event-ID` |
| **No** CORS header on `/admin/*` | ✅ zero `access-control-*` headers |
| **SSE survives past the router's 30s default** | ✅ held open 75s; the annotation does what it claims |
| A pod restart resumes rather than duplicating | ✅ same `gameId`, 1 row, `epoch=2`, same token still valid |
| The db-init Job migrates an empty schema and exits | ✅ "schema migration complete", Job `complete` |
| The chart publishes to Harbor OCI and pulls back | ✅ robot account + router CA; `--app-version` becomes the default image tag |
| GitHub → Gitea mirror | ✅ both repos, workflow green, branches and `.engine-ref` present in Gitea |

### The runner has now executed it — and the answers were not the expected ones

This section used to end "the Gitea build job has never executed", naming the runner's own
environment as the last unknown. It has now run end to end. Everything the runner was *suspected* of
turned out to be fine; every actual failure came from somewhere else.

| Open question | Answer |
|---|---|
| Can the runner run kaniko? | ✅ yes — the docker socket is mounted into job containers |
| Cold Gradle build inside kaniko (§10's second risk) | ✅ ~90 s |
| Does `actions/setup-java@v4` resolve there? | ❌ **removed** — it fetches ~190 MB, which cannot arrive (below) |
| Do the DB-backed tests actually run in CI? | ✅ **yes** — 47 test classes against a real PostgreSQL via Testcontainers |

**9. The runner's Docker daemon has the wrong MTU, and it silently eats large downloads.**
This is the one worth remembering. `dind` hands every container an MTU of 1500 while the pod network
underneath it is 1400, so any response whose path emits full-size segments is **dropped without an
error** — the connection opens, TLS completes, then nothing arrives. Small responses are unaffected,
which is exactly why it never looks like a network fault. Measured from a container on that daemon:

| Source | Size | Result |
|---|---|---|
| `registry.npmjs.org` | 4 MB | ✅ |
| `repo1.maven.org` | 1 MB | ✅ |
| `get.helm.sh` | 17 MB | ❌ timeout, 0 bytes |
| `gradle-8.14-bin.zip` | 137 MB | ❌ timeout, 0 bytes |
| the same 137 MB, same image, network created with `--opt com.docker.network.driver.mtu=1400` | 137 MB | ✅ complete, in under a second |

It had already been paid for three times in three costumes: `curl: (28) SSL connection timeout` on
helm (read as a flaky mirror), `setup-node` hanging on a GitHub release asset in the sibling manager
pipeline (read as a broken action), and the Gradle wrapper's `failed: timeout (10000ms)` (read as a
bad distribution URL). Hence two rules in `build-publish.yml`: **every tool arrives as an image
layer** — image pulls are performed by the daemon itself, in the pod's network namespace, at the
pod's MTU — and **kaniko runs on a per-run network created at 1400**, because the Dockerfile's first
act is `./gradlew`.

The real fix is `--mtu=1400` on the runner's `dind` sidecar, which would let all four repos delete
these workarounds. That is a cluster change, in the gitops repo, and is deliberately not made here.

**9a. …and the first attempt at that workaround quietly claimed Harbor's own subnet.**
Giving kaniko a *per-run* network let Docker choose the subnet, which on this daemon is not the
usual `172.x`: the 172.16/12 pool is unavailable, so networks are allocated out of
**192.168.0.0/16 in /20 chunks**. The lowest chunk, `192.168.0.0/20`, spans
192.168.0.0–192.168.15.255 — and **Harbor is 192.0.2.10**. A build that drew that chunk put the
registry's own address on its bridge, so ARP went unanswered and kaniko failed at its first act:

    Get "https://registry.example.com/v2/": dial tcp 192.0.2.10:443: connect: no route to host

which reads as a cluster or DNS outage and is neither. Three earlier builds had passed only because
other networks happened to be holding the low chunks — a coin toss, not a fix.

Separating what was measured from what was inferred, because the difference matters if this is ever
revisited. **Measured:** this daemon allocates new networks out of `192.168.x.0/20`; Harbor resolves
to `192.0.2.10`; and a container whose own bridge subnet contains an address nobody answers for
fails with exactly `Host is unreachable` / `no route to host` — the address is *on-link*, so the
kernel ARPs for it instead of routing, gets nothing, and returns `EHOSTUNREACH` rather than a
timeout or a refusal. **Inferred:** that the failing build specifically drew `192.168.0.0/20`. The
network was torn down with the job, so that cannot be recovered — but it is the only allocation that
produces this exact error against this exact address, and pinning the subnet removes the question
rather than answering it.

The build network is now **one shared network with an explicitly pinned subnet** (`172.30.99.0/24`,
checked on the runner for both Harbor reachability and MTU before being committed), created
idempotently because `capacity: 3` allows concurrent builds and the same fixed subnet cannot be
allocated three times. The job asserts both its subnet and its MTU before using it, since a
pre-existing network of that name with either one wrong would silently reintroduce one of these two
failures. Worth knowing beyond this repo: on this cluster *any* `docker network create` that lets
Docker pick the subnet can swallow the LAN the cluster's own services live on.

**9b. Fixed container names cannot be used on this runner either.**
Lifting each tool out of an image was written as `docker create --name helm-bin …`, which is how
the sibling manager pipeline does it. The daemon is **shared by every job on the runner** and
`capacity: 3` lets three run at once, so two concurrent jobs racing for one container name means the
loser dies before it has done anything:

    Error response from daemon: Conflict. The container name "/jdk-bin" is already in use by
    container "73a9b7c1bff1..."

Observed the moment a branch build overlapped a master build of the same commit — i.e. as soon as
anything ran in parallel, which on a three-slot runner is the normal case rather than the unlucky
one. `docker create` returns an id; using that instead is shorter and cannot collide. Worth flagging
to the sibling repos: **`manager`'s `--name helm-bin` carries the identical latent race**, and it
has simply not had two chart jobs overlap yet.

**10. Four workflow defects, each of which read as a different kind of error.**
- **kaniko saw an empty context.** `docker run -v "$PWD:/workspace"` asks the *daemon* to bind a path
  that exists only inside the *job container*; the daemon is a separate `dind` sidecar, so it created
  an empty directory and mounted that. kaniko's `error resolving dockerfile path` was correct and
  read as a typo. The context is now streamed in as a tar over the docker API, and the job asserts
  `server/Dockerfile`, `rulesEngine/src` and `.dockerignore` arrived before starting a build.
- **`${{ secrets.HARBOR_USERNAME }}` interpolated into a `run:` body.** The robot name contains a
  `$`, so bash expanded `$sc-boardgame` before the value was ever used and `set -u` killed the step
  with `line 4: sc: unbound variable` — which reads like a syntax error in the workflow rather than a
  value problem. Secrets now arrive via `env:`, where nothing parses them as source.
- **`.engine-ref: main` initially named a branch that did not exist on Gitea.** An earlier iteration
  claimed `rulesEngine`'s `main` did not mirror because the mirror workflow lived only on
  `ci/gitea-mirror` and had never been merged. This was a measurement error: the workflow triggers on
  `branches: "**"` (every branch), so `main` has been mirrored all along. Verified 2026-07-27:
  Gitea has `main` at `3298dac04` and the pinned SHA is present. This was pinned to a SHA as a
  precaution; that precaution is no longer necessary, but the SHA pin remains deliberate and
  reviewable. See `.engine-ref` for the full correction.
- **The step that reports whether the DB tests ran became a second failure.** The runner invokes
  `run:` with `-e` already set and `set -uo pipefail` does not remove it, so on a build that never
  reached the test task an unmatched glob made `grep` exit 2 — stacking a bogus "exit code 2" on top
  of the real error the step existed to explain.

**11. `deploy/**` is a trigger now.** A pipeline whose correctness can only be established by running
it, but which only runs on `master`, can only be tested by merging — which is how this file reached
three unrunnable states before it published anything. Safe here because the pipeline stops at the
registry: a branch build pushes `server:<sha8>` and nothing else, and the chart stays tag-only.

### What is still not proven

- **§9's end-to-end cluster run has not been repeated against the published artifacts.** §13's run
  used a locally built image. The pipeline's own output is now in Harbor, but no game has yet been
  created from `sc-game-server` 0.1.0 *as published*.

Note (2026-07-27): The earlier claim that `rulesEngine`'s `main` did not mirror has been corrected.
The mirror is up-to-date and the pinned SHA requirement is satisfied. The SHA pin in `.engine-ref`
remains deliberate and reviewable, but `.engine-ref` could name `main` if desired — it is present
on Gitea as claimed in the file's top comment.
