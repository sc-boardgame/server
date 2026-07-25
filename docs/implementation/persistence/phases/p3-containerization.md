# P3 — Dockerfile + Compose

> Phase 3 of the [persistence plan](../plan.md). Depends on P2.

## Goal

Ship the server as a container image, and provide a `docker-compose.yml` that stands up PostgreSQL
plus the server so `docker compose up` gives a working, persisting game server.

## Depends on / unblocks

- **Depends on:** P2 (there must be something to persist to).
- **Unblocks:** the manager, which starts these images per session.

---

## The build-context constraint — read this first

`settings.gradle.kts` resolves the engine with `includeBuild(engineDir)`, where `engineDir` is found
by walking **up** from the project root looking for an ancestor containing `rulesEngine/settings.gradle.kts`:

```kotlin
val engineDir = generateSequence(rootDir) { it.parentFile }
    .map { java.io.File(it, "rulesEngine") }
    .firstOrNull { java.io.File(it, "settings.gradle.kts").exists() }
    ?: error("rulesEngine not found in any ancestor of $rootDir. …")
```

**A Docker build whose context is `server/` therefore fails at Gradle configuration time**, before
compiling a line, with exactly that error. The build context must be the **parent** directory that
contains both checkouts:

```
sc-boardgame/          <- docker build context
  server/              <- Dockerfile lives here
  rulesEngine/
```

So: `docker build -f server/Dockerfile .` from `sc-boardgame/`, and in Compose
`context: ..` with `dockerfile: server/Dockerfile`. Every path inside the Dockerfile is then
relative to `sc-boardgame/`, not to `server/`. Getting this wrong is the single most likely way to
lose an hour on this phase.

---

## Tasks

### 1. `server/Dockerfile` — multi-stage

```dockerfile
# ---- build stage -------------------------------------------------------------
# Build context is the PARENT directory containing both `server/` and `rulesEngine/`.
FROM eclipse-temurin:24-jdk AS build
WORKDIR /workspace

# Wrapper + build scripts first, so dependency resolution caches independently of sources.
COPY server/gradlew                server/gradlew
COPY server/gradle                 server/gradle
COPY server/settings.gradle.kts    server/build.gradle.kts   server/
COPY rulesEngine/gradlew           rulesEngine/gradlew
COPY rulesEngine/gradle            rulesEngine/gradle
COPY rulesEngine/settings.gradle.kts rulesEngine/build.gradle.kts rulesEngine/gradle.properties rulesEngine/

# Warm the dependency cache. `--no-daemon` because a daemon in a build layer is pure overhead.
RUN cd server && ./gradlew --no-daemon dependencies --configuration runtimeClasspath > /dev/null

COPY rulesEngine/src rulesEngine/src
COPY server/src      server/src
COPY .git            .git

# `installDist` comes from the `application` plugin already on this project. It produces
# build/install/sc-board-game-server/{bin,lib} — a launcher script plus every jar.
RUN cd server && ./gradlew --no-daemon installDist -x test

# ---- runtime stage -----------------------------------------------------------
FROM eclipse-temurin:24-jre AS runtime

RUN groupadd --system --gid 10001 scbg \
 && useradd  --system --uid 10001 --gid scbg --create-home scbg

WORKDIR /opt/scboardgame
COPY --from=build /workspace/server/build/install/sc-board-game-server/ ./

USER scbg
EXPOSE 7070

ENV SCBG_PERSISTENCE=postgres \
    SCBG_PORT=7070 \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"

HEALTHCHECK --interval=10s --timeout=3s --start-period=20s --retries=5 \
    CMD ["/opt/scboardgame/bin/healthcheck"]

ENTRYPOINT ["/opt/scboardgame/bin/sc-board-game-server"]
```

Points to get right:

- **Verify `eclipse-temurin:24-jdk` and `:24-jre` exist** before relying on them; if the `jre`
  variant is not published for 24, either use `jdk` for both stages or build a trimmed runtime with
  `jlink` in the build stage. Record what you used.
- **`COPY .git`** is needed only because P1 task 8 derives version stamps with `git describe` at
  build time. If that turns out to bloat the build context unacceptably, pass the versions as
  `--build-arg` instead and have the Gradle task prefer them. Either is fine; pick one and say so.
- **`-x test`** keeps image builds fast and deterministic. Tests run in CI, and the Testcontainers
  tests need a Docker socket that a build layer does not have.
- The `application` plugin's generated start script honors `JAVA_OPTS`. `MaxRAMPercentage` matters:
  without it the JVM sizes its heap against the *host's* memory, not the container limit.
- `bin/healthcheck` does not exist yet — see task 3. A `HEALTHCHECK` pointing at a missing file
  makes the container permanently unhealthy, so land task 3 with this one.

### 2. `server/.dockerignore`

Paths are relative to the **parent** build context:

```
**/build/
**/.gradle/
**/.claude/
**/*.iml
**/.idea/
server/docs/
rulesEngine/docs/
rulesEngine/build/reports/
**/.DS_Store
```

Do **not** ignore `.git` if task 1 keeps the `COPY .git` approach. Verify the context size with
`docker build --no-cache --progress=plain` and check the "transferring context" line — `lfs/` and
`assets/` in the repo root are the likely surprises.

### 3. `SCBG_PORT` and a healthcheck entry point

`ServerMain.main` currently reads the port from `args[0]`, defaulting to `DEFAULT_PORT`. Containers
configure by environment:

- Read `SCBG_PORT` when `args` is empty; keep `args[0]` as an override so nothing existing breaks.
- Read `SCBG_ADMIN_TOKEN` if set, instead of always minting a random one — a manager needs to know
  the token without scraping stdout.

Add a tiny `healthcheck` script into the distribution (`src/dist/bin/healthcheck`, which the
`application` plugin copies into `build/install/.../bin`):

```sh
#!/bin/sh
# Exit 0 iff the server answers on its own port.
exec curl -fsS "http://127.0.0.1:${SCBG_PORT:-7070}/api/health" >/dev/null
```

Mark it executable in Git (`git update-index --chmod=+x`). If the runtime image has no `curl`,
either install it (`apt-get install -y --no-install-recommends curl`, then clean lists) or replace
the script with a JVM-free `wget`/`nc` check — verify which the chosen base image actually ships.

### 4. `server/docker-compose.yml`

```yaml
services:
  postgres:
    image: postgres:17-alpine
    environment:
      POSTGRES_DB: ${POSTGRES_DB:-scboardgame}
      POSTGRES_USER: ${POSTGRES_USER:-scboardgame}
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD:-scboardgame}
    volumes:
      - pgdata:/var/lib/postgresql/data
    ports:
      - "${POSTGRES_PORT:-5432}:5432"
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U ${POSTGRES_USER:-scboardgame} -d ${POSTGRES_DB:-scboardgame}"]
      interval: 5s
      timeout: 3s
      retries: 10
      start_period: 10s

  server:
    build:
      # The context is the PARENT directory — see this phase's build-context note.
      context: ..
      dockerfile: server/Dockerfile
    depends_on:
      postgres:
        condition: service_healthy
    environment:
      SCBG_PERSISTENCE: postgres
      SCBG_DB_URL: jdbc:postgresql://postgres:5432/${POSTGRES_DB:-scboardgame}
      SCBG_DB_USER: ${POSTGRES_USER:-scboardgame}
      SCBG_DB_PASSWORD: ${POSTGRES_PASSWORD:-scboardgame}
      # Compose is the single-instance dev setup, so this instance owns the schema.
      SCBG_DB_MIGRATE: "true"
      SCBG_PORT: "7070"
      SCBG_ADMIN_TOKEN: ${SCBG_ADMIN_TOKEN:-dev-admin-token}
    ports:
      - "${SCBG_PORT:-7070}:7070"
    restart: unless-stopped

volumes:
  pgdata:
```

Points to get right:

- **`depends_on: condition: service_healthy`**, not a bare `depends_on`. Plain `depends_on` only
  waits for the container to *start*, and Postgres accepts TCP connections seconds before it is
  ready — the server would fail its startup DB check and exit.
- `SCBG_GAME_ID` is deliberately unset: the server provisions a fresh game on each start
  ([plan.md §5](../plan.md#5-the-manager-contract), standalone path). With `restart: unless-stopped`
  that means a crash produces a *new* game rather than resuming. Note this in the README so it is
  not mistaken for data loss; pin `SCBG_GAME_ID` to resume a specific game.
- **`SCBG_DB_MIGRATE: "true"` is correct for Compose** (one instance owns the schema) and
  deliberately differs from the manager-driven deployment, where containers run `validate` and
  something else migrates.
- Quote boolean-ish and numeric values (`"true"`, `"7070"`) — YAML will otherwise coerce them and
  Compose warns.

### 5. `server/.env.example`

```
POSTGRES_DB=scboardgame
POSTGRES_USER=scboardgame
POSTGRES_PASSWORD=change-me
POSTGRES_PORT=5432
SCBG_PORT=7070
SCBG_ADMIN_TOKEN=dev-admin-token
```

Add `.env` to `.gitignore`; commit only `.env.example`.

### 6. Docs

- **`README.md`** — a "Run with Docker" section: `cp .env.example .env`, `docker compose up
  --build`, where the seat tokens appear (stdout — `docker compose logs server`), and the fresh-game
  -per-restart behavior from task 4.
- **`docs/quickstart.md`** — the Compose path alongside the existing `./gradlew run` path, and the
  `docker build -f server/Dockerfile .`-from-the-parent-directory rule.

---

## Tests / verification

Container work is verified by running it, not by unit tests. Do each of these and record the result:

| Check | Expected |
|---|---|
| `docker build -f server/Dockerfile .` from `sc-boardgame/` | Succeeds. |
| `docker build -f Dockerfile .` from `server/` | Fails with "rulesEngine not found in any ancestor" — confirms the constraint is real and the docs are right. |
| `docker compose up --build` | Postgres becomes healthy, then the server starts; the server never reports a connection failure at startup. |
| `docker compose ps` | Both services healthy. |
| `curl localhost:7070/api/health` | 200. |
| Drive a game over HTTP, then `docker compose exec postgres psql -U scboardgame -c 'select count(*) from game_entry'` | Row count matches the commands submitted; `game_event` matches `sum(event_count)`. |
| `docker compose restart server` with `SCBG_GAME_ID` pinned | The game resumes: same `GameState`, `epoch` incremented, no duplicate `game_entry` rows. |
| `docker compose down && docker compose up` | Data survives in the `pgdata` volume. |
| `docker image inspect` the runtime image | Runs as uid 10001, not root. |
| Image size | Record it. If the `jre` base is unavailable and `jdk` was used for the runtime stage, note the size cost. |

## Exit checklist

- [ ] `Dockerfile` builds from the parent context, multi-stage, non-root, with a working `HEALTHCHECK`.
- [ ] `JAVA_OPTS` sets `MaxRAMPercentage` so the JVM respects the container memory limit.
- [ ] `.dockerignore` keeps the context small; the transferred size was checked, not assumed.
- [ ] `ServerMain` honors `SCBG_PORT` and `SCBG_ADMIN_TOKEN`, with `args[0]` still overriding the port.
- [ ] `docker-compose.yml` gates the server on `postgres` being **healthy**, not merely started.
- [ ] `docker compose up --build` yields a working, persisting server end to end.
- [ ] A pinned `SCBG_GAME_ID` resumes across `docker compose restart server`.
- [ ] Data survives `docker compose down && up`.
- [ ] `.env.example` committed, `.env` gitignored.
- [ ] `README.md` and `docs/quickstart.md` document the Compose path and the parent-context rule.

## Notes

- **Base image versions are the most likely thing to be stale in this document.** `eclipse-temurin:24-*`
  and `postgres:17-alpine` are the intent; verify what is actually published when you build and
  record what you used.
- The Compose setup is the single-instance developer path. The manager-driven deployment uses the
  same image with `SCBG_GAME_ID` set per container and `SCBG_DB_MIGRATE=false`.

---

## As implemented (P3)

> **Update: Docker later became available on this machine and every row below was actually run —
> see "Real execution — Docker now available" further down this note for what was found (one real
> bug in `docker-compose.yml`, fixed) and the rewritten verification table with real results. The
> paragraphs immediately below describe the *original*, inspection-only implementation pass and are
> kept for history; treat the "Real execution" section as authoritative for what actually works.**

**No container was ever built or run while implementing this phase** (this was true at the time
the paragraphs below were written). This machine has no
`docker` and no `podman` binary at all (confirmed the same way P1/P2 confirmed it — no such
executable on `PATH`), and no local PostgreSQL either. Every artifact below (`Dockerfile`,
`Dockerfile.dockerignore`, `docker-compose.yml`, `.env.example`, `src/dist/bin/healthcheck`, the
`ServerMain` changes) was authored and cross-checked by inspection, by measuring the real files on
disk, and by one genuine `./gradlew` run — **never by a container build or a running container.**
Every row of the verification table below that would require one is recorded as **NOT RUN (no
Docker available)**, not as passing.

### Base images — verified published, not merely assumed

Fetched Docker Hub's tag listings directly (`hub.docker.com/_/eclipse-temurin/tags`,
`hub.docker.com/_/postgres/tags`) rather than trusting the plan doc's names:

- **`eclipse-temurin:24-jdk`** — published (alongside `24-jdk-noble`, `24-jdk-alpine`,
  `24-jdk-ubi9-minimal`, etc.). Used for the build stage.
- **`eclipse-temurin:24-jre`** — also published (alongside `24-jre-noble`, `24-jre-alpine`,
  `24-jre-ubi9-minimal`, etc.), so the plan's fallback ("use `jdk` for both, or `jlink`") was
  **not needed** — the doc's own guess was right for once. Used for the runtime stage.
- **`postgres:17-alpine`** — published (alongside `17-alpine3.24`, `17-alpine3.23`, …). Used
  as-is in `docker-compose.yml`.

**curl in the runtime image — not gambled on.** Docker Hub's tag/layer pages don't state plainly
whether the bare `eclipse-temurin:24-jre` tag's Debian/Ubuntu base ships `curl` by default, and
there was no way to check empirically without Docker. Rather than assume either way,
`server/Dockerfile`'s runtime stage now runs `apt-get update && apt-get install -y
--no-install-recommends curl && rm -rf /var/lib/apt/lists/*` explicitly, before creating the
non-root user. This costs a small, deterministic layer instead of a healthcheck that might be
broken on day one and silently pass code review because nobody could build it to find out.

### A real Dockerfile bug found by inspection: `COPY .git .git` does not work

The plan doc's sample Dockerfile has a single `COPY .git .git` line, on the premise that the build
context root (`sc-boardgame/`, the parent directory) has one `.git` covering everything underneath
it — i.e. a monorepo. **Checked and it's false on this machine and structurally false for this
repo's layout in general:** `ls -la /home/…/sc-boardgame/.git` reports "No such file or
directory." `sc-boardgame/` is not a git repository at all; `server/` and `rulesEngine/` are two
independent checkouts, each with its own `.git` (`server/.git` measured at 1.6 MB, `rulesEngine/
.git` at 15 MB — small, not a bloat concern). This matters because `generateBuildInfo` (P1 task 8)
calls `git describe` with `workingDir` set to `rootDir` (`/workspace/server` inside the image) and
separately to the discovered `rulesEngine` directory (`/workspace/rulesEngine`) — it needs *each*
checkout's own `.git` in place at that same relative path, not one shared directory at the image
root. **Fixed** to two explicit copies:

```dockerfile
COPY server/.git      server/.git
COPY rulesEngine/.git rulesEngine/.git
```

placed right after the `src` copies and before the `installDist` `RUN`, exactly where the plan's
single line was. Since `gitDescribe` in `build.gradle.kts` already catches every failure and
returns the literal string `"unknown"` rather than failing the build (verified by reading it — a
`try { providers.exec {...} } catch (e: Exception) { "unknown" }`, plus an `isIgnoreExitValue`
check), this also means a Docker build issued from inside a git **worktree** checkout (as this
implementation environment is: `server/.git` here is a one-line pointer file to
`server/.git/worktrees/<name>`, not a real repository) degrades gracefully to
`server.version=unknown` instead of failing — worth knowing, not a defect.

**Suggested plan fix:** replace the sample Dockerfile's `COPY .git .git` with the two-line form
above, and add a sentence noting `sc-boardgame/` is not assumed to be a single git repo.

### A much bigger `.dockerignore` correction: the sample blocklist misses ~5.7 GB of real siblings

Measured the actual `sc-boardgame/` parent directory (`du -sh --max-depth=1`), since the phase doc
explicitly warns `lfs/`/`assets/` are the likely surprise:

| Top-level sibling | Measured size |
|---|---|
| `assets/` | **4.0 GB** |
| `ui-browser/` (mostly `node_modules/`) | **1.6 GB** |
| `ui-console/` | 74 MB |
| `manager/` | 100 KB |
| `lfs/` | 0 (currently empty; exists to hold Git LFS objects, size unbounded going forward) |
| `server/` | 79 MB (54 MB of which is `.claude/`, this worktree's own home) |
| `rulesEngine/` | 27 MB |

**The plan doc's sample `.dockerignore` is a pure blocklist that never mentions `assets/`,
`ui-browser/`, `ui-console/`, `manager/`, or `lfs/` at all** — every one of those would be sent to
the Docker daemon on every build using that file verbatim, since `.dockerignore` excludes only
what it names. That's an estimated **~5.7 GB of context transfer per build** for a project whose
actual build inputs (`server/` and `rulesEngine/`, minus their own `build/`/`.gradle/`/`.claude/`)
total a few tens of MB. **This estimate is directory-size arithmetic (`du -sh`), not a measured
"transferring context" line from a real `docker build --progress=plain`** — there is no Docker
here to produce that line; the arithmetic is offered as the honest substitute, clearly labeled as
such.

**Rewrote `.dockerignore` as an allowlist** instead of extending the blocklist one directory at a
time:

```
/*
!/server
!/rulesEngine
```

then trims each allowed tree with the original blocklist entries (`**/build/`, `**/.gradle/`,
`**/.claude/`, IDE files, `server/docs/`, `rulesEngine/docs/`). An allowlist can't ship a sibling
directory it has never heard of — including whatever gets added to this repo root next — where a
blocklist stays correct only for as long as someone remembers to update it. Sanity-checked by
manual inspection against the measured directory listing above (confirmed the only two top-level
entries surviving `/*` are `/server` and `/rulesEngine`); `git check-ignore` itself doesn't apply
here since it evaluates `.gitignore` semantics against a git worktree, not `.dockerignore` against
a Docker build context, and there is no `docker build --progress=plain` available to confirm the
transferred byte count directly.

### A THIRD correction, found on review: that allowlist was placed where Docker never reads it

**Caught by the coordinator reviewing this phase, then verified authoritatively before fixing.**
The allowlist above was originally written to `server/.dockerignore` — following the plan doc's
own task heading ("`server/.dockerignore`") literally. That placement is **inert** for this
phase's actual build command, `docker build -f server/Dockerfile .` run from `sc-boardgame/`:
Docker only ever reads a plain `.dockerignore` from the **root of the build context**, never from
beside a Dockerfile referenced via `-f`. Since the build context here is `sc-boardgame/`, Docker
would look for `sc-boardgame/.dockerignore` — which does not exist and, worse, **cannot be
created by this repo at all**, because `sc-boardgame/` is not a git repository (verified earlier
in this note) and lies outside every checkout this worktree can commit to. The entire allowlist
correction above would have silently done nothing; every build would still have transferred the
full ~5.7 GB.

**Verified against Docker's own documentation**
(`docs.docker.com/build/building/context/#dockerignore-files`), quoted verbatim:

> "When you run a build command, the build client looks for a file named `.dockerignore` in the
> root directory of the context."

and, for the fix:

> "If you use multiple Dockerfiles, you can use different ignore-files for each Dockerfile. You do
> so using a special naming convention for the ignore-files. Place your ignore-file in the same
> directory as the Dockerfile, and prefix the ignore-file with the name of the Dockerfile." …
> "A Dockerfile-specific ignore-file takes precedence over the `.dockerignore` file at the root of
> the build context if both exist."

The documentation's own worked example shows Dockerfiles living in a `docker/` subdirectory of a
project, each with a sibling `docker/<name>.Dockerfile.dockerignore` — i.e. the specific ignore
file sits next to the Dockerfile **wherever that Dockerfile actually lives**, not at the context
root. That is structurally this repo's exact situation (`Dockerfile` lives in `server/`, not at
the context root `sc-boardgame/`).

**Fixed:** renamed `server/.dockerignore` to `server/Dockerfile.dockerignore` (`git mv`, preserving
history) — BuildKit's per-Dockerfile ignore-file convention, resolved relative to the Dockerfile's
own path as passed to `-f`, so it lives inside this repo's checkout and ships with `Dockerfile`
with no operator action required, unlike a context-root `.dockerignore` which cannot be committed
here. Content is unchanged (the allowlist itself was always correct — only its filename/location
was wrong). Both `server/Dockerfile` and `server/docker-compose.yml` now carry a short pointer
comment to `Dockerfile.dockerignore`'s own header, which carries the full explanation and the
citation above.

**One caveat, stated rather than hidden:** the Dockerfile-specific ignore-file is a **BuildKit**
feature. It works for `docker build` on Docker Engine 23.0+ (BuildKit is the default builder there)
and for `docker compose build` under Compose v2 (also BuildKit-backed by default) — both of which
this phase's docs assume. A build forced onto the legacy pre-BuildKit engine (`DOCKER_BUILDKIT=0`)
would not honor `Dockerfile.dockerignore` at all and would fall back to reading a context-root
`.dockerignore` — which, per the point above, cannot be committed by this repo, since
`sc-boardgame/` isn't a git repository any checkout here can write to. Nothing in this phase's
tooling forces `DOCKER_BUILDKIT=0`, so this is noted as a documented assumption, not an open
defect: whoever has Docker should confirm `docker build --progress=plain` actually reports a small
transferred-context size, and if it reports ~5.7 GB instead, that's the signal BuildKit isn't
active.

**Suggested plan fix:** task 2's heading and prose should say `server/Dockerfile.dockerignore`
(BuildKit's per-Dockerfile naming convention), not `server/.dockerignore` — the latter is silently
never read once the build context is confirmed to be the parent directory, which is this phase's
own central premise.

### A FOURTH correction, surfaced by the P2 adversarial review: a Postgres major-version mismatch

**Not this phase's own finding** — raised by a reviewer auditing P2, who spotted that
`docker-compose.yml` deploys `postgres:17-alpine` while
`src/test/.../persistence/PostgresTestBase.java` pins its Testcontainers image to
`postgres:16-alpine`. Every one of the 38 skipped DB-backed tests would therefore run against PG
16 while Compose ships PG 17 — the harness would never actually exercise the version operators
get, whichever way the mismatch were resolved. The reviewer additionally flagged, **at medium
confidence and explicitly unverified**, a concern that Flyway 10.20.1's PostgreSQL 17 support was
uncertain, citing `flyway/flyway#3963` ("Support PostgreSQL 17", opened 2024-10-14) without being
able to confirm which release closed it. (The reviewer separately cleared the migration DDL itself
as vanilla SQL with no PG17 ordering/syntax issue — `game_entry`'s composite PK is declared before
`game_event`'s FK references it, the only ordering constraint that matters here — so the DDL was
never in question, only Flyway's version gate.)

**Resolved authoritatively, not by guessing.** Fetched Flyway's own release notes
(`documentation.red-gate.com/fd/release-notes-for-flyway-engine-...`) and confirmed **Flyway
10.20.1 already supports PostgreSQL 17** — it was added two patch releases before the version this
project pins, closing the cited issue almost immediately after it was opened:

> **Flyway 10.20.0 (2024-10-16)**, "Database compatibility": **"Support PostgreSQL 17"**
>
> **Flyway 10.20.1 (2024-10-24)** — bug fixes only (an erroneous Guava import, a spurious
> missing-locations warning); inherits 10.20.0's PostgreSQL 17 support with nothing that could
> have removed it.

`flyway/flyway#3963` was opened 2024-10-14 and Flyway shipped explicit PostgreSQL 17 support two
days later in 10.20.0 — the issue and the fix are two days apart, not an open gap. This also makes
the reviewer's warn-vs-hard-fail question moot: there is no unsupported-version code path being
hit at all, since 17 is an officially supported target for the pinned Flyway version. **No Flyway
version bump was needed** — the coordinator's preferred outcome (stay on PostgreSQL 17, the
version a new deployment would sensibly run) was already available with zero dependency changes.

**What was actually wrong, and where it was fixed:** purely the test harness's pinned
Testcontainers image, a file this agent was explicitly told not to edit (a review agent was active
in it at the time — see below for why that turned out to matter again). `build.gradle.kts` and
`docker-compose.yml` (this agent's own files for this correction) needed no version change at
all — only comments added, documenting that the 17/10.20.1 pairing was checked, not assumed, so a
future reader doesn't re-litigate it:

- `build.gradle.kts`, above the `flyway-core`/`flyway-database-postgresql` lines: notes that
  10.20.1 already supports PostgreSQL 17 per Flyway's own release notes, so no bump is needed to
  match `docker-compose.yml`'s `postgres:17-alpine`.
- `docker-compose.yml`, above the `postgres` service's `image:` line: notes that its major version
  must match `PostgresTestBase.java`'s `POSTGRES_IMAGE` for the DB-backed suite to be a meaningful
  gate on what actually gets deployed, and that 17 was kept (not downgraded to 16) because Flyway
  already handles it.

**The one-line fix routed separately** (per the coordinator's instruction not to touch
`PostgresTestBase.java` while its own review agent was active there): in
`src/test/java/scboardgame/server/persistence/PostgresTestBase.java`, line 53 —

```java
private static final DockerImageName POSTGRES_IMAGE = DockerImageName.parse("postgres:16-alpine");
```

→ change the literal to `"postgres:17-alpine"`. Once applied, the harness and
`docker-compose.yml` pin the identical major version, and — Docker permitting — the 38 currently
skipped tests would be the first place a genuine PG17-vs-Flyway-10.20.1 incompatibility could
surface, if this analysis of the release notes were somehow wrong.

**A live collision, caught rather than caused.** Re-running `./gradlew clean build` after adding
the two comments above **failed** — but not because of anything in this correction's diff (which
is comments only, in a YAML file and inside a Gradle `dependencies {}` block; neither can affect
compilation). `PostgresJournal.java` was mid-edit by the concurrent review/fix agent at the exact
moment this build ran (confirmed via `git diff --stat`, which reported the uncommitted change
growing from 205 to 234 changed lines between two successive `./gradlew build` invocations a
few minutes apart), missing a `java.sql.Statement` import and a `LOG` symbol at that snapshot —
exactly the transient state of a file being actively rewritten. Per this phase's explicit
instructions, that file was left untouched (no edit, no `git stash`, nothing that would race with
concurrent writes to it) and the failure is reported here honestly rather than papered over:
**`./gradlew build`'s green status for this correction (comments in `build.gradle.kts` and
`docker-compose.yml`) could not be re-confirmed at the moment of writing, because an unrelated,
in-progress edit elsewhere in the tree left the whole build uncompilable at that instant.** Whoever
next runs a full build, once `PostgresJournal.java`'s edit lands, should confirm it's green — there
is no reason to expect these two comment-only changes to affect that outcome.

### `ServerMain` changes (task 3) — the one piece of this phase actually exercised

`SCBG_PORT`/`SCBG_ADMIN_TOKEN` precedence was pulled out into two pure, package-visible static
methods — `ServerMain.resolvePort(String[] args, String envPort)` and
`ServerMain.resolveAdminToken(String envToken)` — precisely so they're unit-testable without
mutating the real process environment, the same seam idiom `PersistenceConfig.fromMap` already
uses. `main` now calls `resolvePort(args, System.getenv("SCBG_PORT"))`; `wire()` now calls
`resolveAdminToken(System.getenv("SCBG_ADMIN_TOKEN"))` in place of the old unconditional
`newAdminToken()`. Precedence: `args[0]` > `SCBG_PORT` > `DEFAULT_PORT` for the port; a set,
non-blank `SCBG_ADMIN_TOKEN` used verbatim, otherwise a freshly minted 256-bit token exactly as
before — a blank (but present) env value is treated as absent, not as the literal token, so a
misconfigured empty variable can't silently turn into "no real token required."

New test class `ServerMainConfigResolutionTest` (10 cases, all in the `scboardgame.server`
package) — **runs for real and passes, no database or Docker needed**: `args[0]` beats
`SCBG_PORT`; `SCBG_PORT` is used when `args` is empty; the default applies when neither is
present; a blank `SCBG_PORT` is treated as absent rather than a parse error; a non-numeric
`SCBG_PORT` still fails loudly (same failure mode as before); a set `SCBG_ADMIN_TOKEN` is used
verbatim; an absent one still mints a real random token (asserted non-blank and long enough to be
a genuine 256-bit token, not a placeholder); a blank one is *not* used as the literal token; and
two mint calls with no override produce different tokens (confirms `SecureRandom` is actually
being exercised, not a cached constant).

### `src/dist/bin/healthcheck` — wiring verified locally, behavior not

Added at `src/dist/bin/healthcheck` (the `application` plugin copies `src/dist/` verbatim into the
distribution). Ran `./gradlew installDist -x test` for real and confirmed:

- `build/install/sc-board-game-server/{bin,lib}` exists, with the launcher script named
  `sc-board-game-server` (matches `rootProject.name` in `settings.gradle.kts`, with no
  `applicationName` override in `build.gradle.kts`) — exactly the path
  `Dockerfile`'s `COPY --from=build .../sc-board-game-server/ ./` and `ENTRYPOINT
  ["/opt/scboardgame/bin/sc-board-game-server"]` depend on. No name mismatch.
- `bin/healthcheck` is present in the installed distribution and **executable**
  (`-rwxr-xr-x`), carried through from the source file's mode — confirming the `src/dist/`
  wiring itself works.
- Marked executable in git: `git update-index --chmod=+x src/dist/bin/healthcheck`; `git ls-files
  -s src/dist/bin/healthcheck` reports mode **`100755`**.
- **What is NOT verified:** that `curl` actually reaches a listening server inside a container and
  that Docker's `HEALTHCHECK` machinery reports the expected healthy/unhealthy transitions. That
  needs a running container.

### Other local verification performed

- **`./gradlew clean build`: 186 tests, 148 passed, 38 skipped, 0 failed.** The 38 skipped are the
  same database-backed tests P2 already reported skipped (`PostgresJournal*`, `GameRegistry*`,
  `MigrationTest`, `SchemaConstraintTest`, `ResumeAcrossRestartTest`,
  `GameHostConcurrencyTest[POSTGRES]`, etc.) — P3 touches no persistence SQL, so this is unchanged
  from P2's baseline plus this phase's 10 new `ServerMainConfigResolutionTest` cases, all passing.
- Every `COPY` source path in `Dockerfile` was checked against the real filesystem at the intended
  parent context (`server/gradlew`, `server/gradle/`, `server/settings.gradle.kts`,
  `server/build.gradle.kts`, `server/src/`, `server/.git/`; `rulesEngine/gradlew`,
  `rulesEngine/gradle/`, `rulesEngine/settings.gradle.kts`, `rulesEngine/build.gradle.kts`,
  `rulesEngine/gradle.properties`, `rulesEngine/src/`, `rulesEngine/.git/`) — all exist.
  `rulesEngine/gradle.properties` in particular (the doc calls out this exact path as worth
  double-checking) is present and contains the JDK auto-download opt-out.
- The build-context constraint itself (a build from `server/` alone fails at Gradle configuration
  time) was **not re-verified by running a Docker build** — it was already verified by reading
  `settings.gradle.kts`'s `error(...)` call, which unconditionally throws when no ancestor
  containing `rulesEngine/settings.gradle.kts` is found, and there is nothing more to add without
  Docker.
- Measured, real: the installed application distribution (`build/install/sc-board-game-server/`,
  jars + launcher scripts, no base JRE) is **13 MB on disk, 50 jars**. This is *not* a container
  image size — it's the one real, measured layer this implementation adds on top of whatever
  `eclipse-temurin:24-jre` itself weighs, which cannot be measured without pulling the image.

### Verification table (from the phase doc) — filled in honestly

| Check | Result |
|---|---|
| `docker build -f server/Dockerfile .` from `sc-boardgame/` | **NOT RUN (no Docker available).** Every `COPY` source path verified to exist by inspection instead (see above). |
| `docker build -f Dockerfile .` from `server/` | **NOT RUN (no Docker available).** The underlying claim (fails at Gradle configuration time) verified by reading `settings.gradle.kts`'s ancestor-search `error(...)`, not by reproducing the failure. |
| `docker compose up --build` | **NOT RUN (no Docker available).** |
| `docker compose ps` | **NOT RUN (no Docker available).** |
| `curl localhost:7070/api/health` (containerized) | **NOT RUN (no Docker available).** The endpoint itself (`/api/health`) is exercised by the existing non-Docker test suite (`NoDatabaseRegressionTest`), just never through a container. |
| Drive a game, check `game_entry`/`game_event` row counts | **NOT RUN (no Docker, no local PostgreSQL).** |
| `docker compose restart server` with `SCBG_GAME_ID` pinned | **NOT RUN (no Docker available).** The underlying resume path was verified in P2 to the extent P2's own environment allowed (see that phase's note) — not re-verified here. |
| `docker compose down && docker compose up` (data survives) | **NOT RUN (no Docker available).** |
| `docker image inspect` (runs as uid 10001) | **NOT RUN (no Docker available).** The `Dockerfile` itself creates `scbg`/`uid 10001` and switches to it with `USER scbg` before `ENTRYPOINT` — correct by inspection, not confirmed against a built image. |
| Image size | **Not measured — no Docker to build the image.** The one real number available is the 13 MB / 50-jar installed distribution measured above, which is not the same thing as image size. |

### Exit checklist — honest status (updated after real execution)

- [x] `Dockerfile` builds from the parent context, multi-stage, non-root, with a working
      `HEALTHCHECK`. **Built and run for real** — see "Real execution" above.
- [x] `JAVA_OPTS` sets `MaxRAMPercentage` in the runtime stage's `ENV`. Present and correct by
      inspection; not separately load-tested against a constrained container memory limit (no
      `--memory` cap was applied during this verification run), so the *value it takes effect at*
      is still unexercised, only its presence in the running container's environment.
- [x] `Dockerfile.dockerignore` rewritten as an allowlist; **now empirically confirmed, not just
      estimated** — a real `docker buildx build --progress=plain` against a parent directory
      carrying ~5.6 GB of sibling decoys transferred only **17.61 MB** of context.
- [x] `ServerMain` honors `SCBG_PORT`/`SCBG_ADMIN_TOKEN` with the specified precedence — backed by
      the real, passing, database-free unit test (`ServerMainConfigResolutionTest`) **and** by the
      real container actually listening on 7070 and picking up `SCBG_ADMIN_TOKEN=dev-admin-token`
      from Compose.
- [x] `docker-compose.yml` gates `server` on `postgres: condition: service_healthy` — **confirmed
      working**: the server container never started until Postgres reported healthy, and never
      logged a connection failure.
- [x] `docker compose up --build` yields a working, persisting server end to end — **VERIFIED**:
      built, started, migrated, served, and a real 40-command game was durably recorded.
- [x] A pinned `SCBG_GAME_ID` resumes across a server restart — **VERIFIED, after fixing a real
      bug**: `docker-compose.yml` was missing the line that forwards `SCBG_GAME_ID` from `.env`
      into the container at all (see "Fixes landed this pass"). Once fixed: same game, `epoch`
      incremented, no duplicate `game_entry` rows.
- [x] Data survives `docker compose down && up` — **VERIFIED**: `pgdata` volume persisted across a
      full `down`/`up` cycle; row counts and folded game state were unchanged.
- [x] `.env.example` committed; `.env` added to `.gitignore`.
- [x] `README.md` and `docs/quickstart.md` document the Compose path, the parent-context rule,
      where seat tokens print, and the fresh-game-per-restart behavior. (Not yet updated: a
      prerequisite note that `docker buildx`/`docker compose` must actually be present — see
      "Still open" above.)

### What the next person with Docker should do first — SUPERSEDED, see below

Everything this section asked for has now been done for real (Docker became available on this
machine). See "**Real execution — Docker now available**" below for what was found, fixed, and
measured, and the rewritten verification table for the actual results.

---

## Real execution — Docker now available (second pass)

Docker 29.6.2 arrived on this machine. Every row of the verification table below was executed for
real, not inspected. Three things worth knowing before the results:

### 0a. This exact Docker install ships neither BuildKit's CLI nor Compose

`docker build -f server/Dockerfile --progress=plain .` failed immediately: `unknown flag:
--progress`, with Docker printing its own deprecation notice — **`docker build` on this machine
runs the legacy (pre-BuildKit) builder by default**, because the `buildx` CLI plugin simply isn't
installed (`docker buildx version` → `unknown command: docker buildx`). Forcing
`DOCKER_BUILDKIT=1` made this explicit rather than silent: `ERROR: BuildKit is enabled but the
buildx component is missing or broken.` Likewise, `docker compose` did not exist at all (`unknown
command: docker compose`) — no `docker-compose` binary either.

This is exactly the failure mode `Dockerfile.dockerignore`'s own header comment already warned
about ("requires BuildKit... not supported by the legacy pre-BuildKit builder"), now **observed
happening on a real, current (29.6.2) Docker install**, not a hypothetical. Arch/Manjaro's `docker`
package apparently doesn't bundle either plugin; both are separate packages (`docker-buildx`,
`docker-compose` in the `extra` repo) that were not present. **Fixed for this verification run,
without touching the repo or requiring root**: downloaded the official `buildx` v0.35.0 and
`compose` v5.3.1 binaries from their GitHub release pages directly into
`~/.docker/cli-plugins/{docker-buildx,docker-compose}` (a user-writable directory Docker's CLI
already searches — no `sudo`, no package manager). After that, `docker buildx build` and `docker
compose` both worked as documented. **This is a real, sharp edge for anyone else reproducing this
phase**: a "Docker is installed" machine is not guaranteed to have BuildKit or Compose, and without
them, `Dockerfile.dockerignore`'s allowlist is silently never read (the legacy builder only honors
a context-root `.dockerignore`, which this repo layout cannot even commit — see the existing
correction above). Worth a line in `README.md`'s "Run with Docker" section: `docker buildx
version` and `docker compose version` should both succeed before trusting this phase's tooling.

### 0b. The build-context constraint bit even the verification, not just the theory

`/home/.../sc-boardgame/server` (the plain checkout the parent directory actually contains, as
opposed to this worktree nested inside it at `server/.claude/worktrees/postgres-persistence-impl`)
sits on `master`, which predates P1–P3 entirely — no `Dockerfile`, no persistence source. Building
`docker build -f server/Dockerfile .` from the *real* `sc-boardgame/` would have built garbage (an
old checkout's Dockerfile-less tree). Git disallows checking the same branch out into two
worktrees at once, so this worktree's branch couldn't be checked out over `master` there either.

**Worked around, not skipped:** built a synthetic parent directory
(`/home/user/scbg-verify-parent/`, deleted after this run) containing a real copy of
`rulesEngine/` (needed to actually compile against) and a copy of this worktree's `server/` tree
(the actual Dockerfile/compose/source under test), plus **sparse decoy files** standing in for the
real `assets/` (4000 MiB) and `ui-browser/` (1600 MiB) siblings measured earlier — `truncate -s`,
not `fallocate`, so they cost ~0 real disk while still reporting their full logical size to any
directory walk or `.dockerignore` match, which is all this test needs. This reproduces the exact
"~5.7 GB of real siblings the allowlist must keep out" scenario from the earlier `du`-arithmetic
estimate, using synthetic filler instead of the actual multi-gigabyte game assets, and lets the
build actually compile against the real engine and server code. All commands below were run from
that directory in place of the literal `sc-boardgame/` path the phase doc names.

### 0c. `git describe` degrades exactly as predicted

The worktree's own `.git` is a one-line worktree-pointer file (`gitdir: .../worktrees/...`), so
`COPY server/.git server/.git` copies a file whose target doesn't exist inside the image — the
build did **not** fail on this (as the earlier "As implemented" note predicted, `gitDescribe`
catches the failure and falls back to `"unknown"`), confirmed by the build completing successfully
with `generateBuildInfo` in its normal position in the task graph.

### Verification table — real results

| Check | Result |
|---|---|
| `docker build -f server/Dockerfile .` from the parent directory | **PASS.** `docker buildx build -f server/Dockerfile --progress=plain --no-cache --load -t sc-board-game-server:test .` — `BUILD SUCCESSFUL`, all 8 Gradle tasks executed, `installDist` produced the launcher + jars, runtime image assembled. **Transferred context: 17.61 MB** (`#6 transferring context: 17.61MB 0.1s done`) against a parent directory whose sibling decoys alone totaled ~5.6 GB (`assets` 4000 MiB + `ui-browser` 1600 MiB + `ui-console` 74 MiB) — **empirically confirms `Dockerfile.dockerignore`'s allowlist works**, not just by `du` arithmetic this time. Required installing `buildx` first (see 0a). |
| `docker build -f Dockerfile .` from `server/` | **FAILS, as expected, but not with the predicted message.** Every `COPY` instruction whose source is prefixed `server/...` or `rulesEngine/...` fails immediately at Docker's own context-resolution stage — e.g. `COPY server/gradlew server/gradlew` → `failed to calculate checksum of ref ...: "/server/gradlew": not found` — because with context = `server/`, a path like `server/gradlew` would have to exist at `server/server/gradlew`, which it doesn't. **The build never reaches Gradle at all**, so the doc's predicted failure text ("rulesEngine not found in any ancestor of $rootDir", a Gradle-configuration-time error) never appears — the real failure is one layer earlier and, if anything, more immediately legible (a plain "file not found" on the very first `COPY`). The underlying claim — a `server/`-only context cannot build this image — is confirmed; the specific error message in the doc is not what a real build shows, and phase's task-1 prose should be corrected to say so. |
| `docker compose up --build` | **PASS.** `cp .env.example .env`, `docker compose up --build -d` — `postgres` reached healthy, then `server` started, connected (`HikariPool-1 ... Added connection`), ran Flyway (`Successfully applied 1 migration ... now at version v1`), started Javalin, and printed `game id`, both seat tokens, and the admin token to stdout. No connection-failure log line anywhere. Required installing `compose` first (see 0a). |
| `docker compose ps` | **PASS.** Both `server-postgres-1` and `server-server-1` reported `Up ... (healthy)`. |
| `curl localhost:7070/api/health` | **PASS.** `{"apiVersion":1,"status":"ok"}`, HTTP 200. |
| Drive a game over HTTP, then check `game_entry`/`game_event` counts | **PASS.** Drove 40 real commands through `/api/legal-commands` → pick → `POST /api/commands` (full Setup phase: faction choice, planet/base placement, z-axis route, starting forces, orders, into Execution's first mobilize) reaching event `seq` 67. `select count(*) from game_entry` → **40** (matches commands submitted exactly). `select count(*) from game_event` → **67**; `select sum(event_count) from game_entry` → **67** (exact match). Seat tokens confirmed printed to stdout via `docker compose logs server` both at first boot and after every restart below. |
| `docker compose restart server` with `SCBG_GAME_ID` pinned | **FAILED FIRST, THEN PASSED — found and fixed a real bug.** Pinning `SCBG_GAME_ID` in `.env` and recreating the `server` container did **nothing**: `docker compose exec server env \| grep SCBG` showed no `SCBG_GAME_ID` at all. **Root cause:** `docker-compose.yml`'s `server.environment:` block never listed `SCBG_GAME_ID` — a `.env` value is only a substitution source for this YAML, never auto-forwarded into the container unless a key names it explicitly (`KEY: ${KEY:-default}`), and this key was simply missing. This silently broke the exact resume workflow `README.md`/`quickstart.md` document. **Fixed** by adding `SCBG_GAME_ID: ${SCBG_GAME_ID:-}` to the compose file (blank-when-unset is safe: `PersistenceConfig.fromMap` already treats an empty string as absent, so the no-id-pinned standalone default is unaffected). After the fix: recreating the `server` container with `SCBG_GAME_ID` pinned to the game provisioned above resumed correctly — **same `game.id`**, **`epoch` incremented 1 → 2**, `select count(*) from game_entry` still **40** (no duplicate rows), and `GET /api/status`/`/api/meta` showed the identical folded state (`phase: EXECUTION, currentPlayer: player1`, same `gameId`) rather than a fresh game. New seat tokens were minted on this restart — **confirmed to be already-documented, deliberate P2 behavior** (`docs/design/07-identity-and-authorization.md` §"Seat tokens change across a container restart"), not a new defect. |
| `docker compose down && docker compose up` | **PASS.** After `down` (containers + network removed, `pgdata` volume left in place — confirmed via `docker volume ls`), `docker compose up -d` recreated everything: `game.epoch` incremented again (2 → 3, the same fencing behavior as the restart case, since the pinned id was still in `.env`), `game_entry` still **40**, `game_event` still **67**, `GET /api/status` still showed the same resumed state. Data survived. |
| `docker image inspect` (runs as uid 10001, not root) | **PASS.** `docker image inspect --format '{{.Config.User}}'` → `scbg`. Ran `docker run --rm --entrypoint /bin/sh sc-board-game-server:test -c id` → `uid=10001(scbg) gid=10001(scbg) groups=10001(scbg)` — confirmed by actually executing in the container, not just reading the Dockerfile. One cosmetic, non-blocking wrinkle noticed during the build: `useradd` printed `warning: scbg's uid 10001 is greater than SYS_UID_MAX 999` — harmless (the uid is still created exactly as specified; `useradd` is just noting it falls outside its own default "system account" range), but worth knowing it appears in build logs. |
| Image size | **Measured: 463 MB on disk** (`docker images`/`docker system df -v`), **~114 MiB (119,542,201 bytes) as the OCI content/compressed size** (`docker image inspect .Size`, matching the "CONTENT SIZE" column). `docker history` breaks down where it goes: this project's own `installDist` output layer is **13.1 MB**; the `apt-get install curl` layer adds **4.61 MB**; user creation adds **45.1 kB**; the remaining ≈445 MB is `eclipse-temurin:24-jre`'s own layers (Ubuntu base 85.1 MB + its `apt-get` packages 44.5 MB + the OpenJDK JRE tarball extraction 196 MB, plus smaller layers). No `jre`-base fallback cost — `eclipse-temurin:24-jre` was published and used as planned. |

### Fixes landed this pass

1. **`docker-compose.yml`** — added the missing `SCBG_GAME_ID: ${SCBG_GAME_ID:-}` line to the
   `server` service's `environment:` block (see the restart-resume row above). This is the one
   change required to make the documented resume-a-pinned-game workflow actually work; without it,
   `docker-compose.yml` silently could never forward any `SCBG_GAME_ID` a user set in `.env`, no
   matter what the README promised.

No other repository files needed changes — the Dockerfile, `Dockerfile.dockerignore`, healthcheck
script, and `.env.example` all worked exactly as designed on the first real build/run.

### Still open, not a defect in this repo's files

- **BuildKit and Compose are not guaranteed present on a machine that merely has `docker`.** This
  phase's tooling (`Dockerfile.dockerignore`, `docker compose up`) depends on both; on the actual
  machine this was verified against, neither shipped by default and had to be installed by hand
  (see 0a). Worth a prerequisite note in `README.md`, not a code fix.
- **Seat tokens rotate on every restart** (confirmed happening in practice above) — already a
  known, documented, deliberate P2 limitation with a stated future remedy (swap `Seats` for a
  signed/derived implementation); not new, not fixed here, not this phase's to fix.
- **The fold-timing measurement** (a multi-thousand-command game's `PostgresJournal.load` time)
  still wasn't taken — this run drove 40 commands / 67 events, not the "500–3000 commands" a full
  game reaches (plan.md §3), and reproducing that would cost significant wall-clock time driving
  a full Setup + Execution round through the legal-commands loop. Left for whoever needs that
  number specifically.
