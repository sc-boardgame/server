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

## As implemented (P3 — not started)

_Record here when the phase closes: the base images actually used, the final image size, the
measured build-context size, and any Dockerfile correction found while building._
