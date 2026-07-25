# ---- build stage -------------------------------------------------------------
# Build context is the PARENT directory containing both `server/` and `rulesEngine/`:
#   docker build -f server/Dockerfile .        # run from sc-boardgame/, NOT from sc-boardgame/server/
# server/settings.gradle.kts locates the engine by walking UP from its own project root looking
# for an ancestor containing rulesEngine/settings.gradle.kts. A build whose context is `server/`
# alone has no such ancestor and fails at Gradle configuration time before compiling a line — see
# persistence/phases/p3-containerization.md's build-context note for the full explanation.
#
# Context-trimming is `Dockerfile.dockerignore`, NOT `.dockerignore` — a plain `.dockerignore`
# next to this file would be silently ignored, since Docker only ever reads a bare `.dockerignore`
# from the ROOT of the build context (sc-boardgame/, which isn't even a git repo here), never from
# beside a Dockerfile referenced via `-f`. See that file's own header comment for the full story.
FROM eclipse-temurin:24-jdk AS build
WORKDIR /workspace

# Wrapper + build scripts first, so dependency resolution caches independently of sources.
COPY server/gradlew                server/gradlew
COPY server/gradle                 server/gradle
COPY server/settings.gradle.kts    server/build.gradle.kts   server/
COPY rulesEngine/gradlew            rulesEngine/gradlew
COPY rulesEngine/gradle             rulesEngine/gradle
COPY rulesEngine/settings.gradle.kts rulesEngine/build.gradle.kts rulesEngine/gradle.properties rulesEngine/

# Warm the dependency cache. `--no-daemon` because a daemon in a build layer is pure overhead.
RUN cd server && ./gradlew --no-daemon dependencies --configuration runtimeClasspath > /dev/null

COPY rulesEngine/src rulesEngine/src
COPY server/src      server/src

# `generateBuildInfo` (P1 task 8) shells out to `git describe --always --dirty` against each
# checkout's OWN .git directory (server/build.gradle.kts's gitDescribe(rootDir) and
# gitDescribe(engineDir), run from /workspace/server and /workspace/rulesEngine respectively) to
# stamp scboardgame-build.properties. A single top-level `COPY .git .git` does not work here:
# unlike a monorepo, sc-boardgame/ (the build context root) is not itself a git repository —
# `server/` and `rulesEngine/` are two independent checkouts, each with its own .git. Each is
# copied to where gitDescribe actually looks for it.
#
# gitDescribe degrades to "unknown" (never fails the build) if a .git directory is missing or
# `git` itself fails, so this is best-effort version stamping, not a build requirement — e.g. a
# build issued from inside a git worktree checkout (server/.git is a one-line pointer file
# outside the build context, not a real repository) still succeeds, just with server.version =
# "unknown".
COPY server/.git      server/.git
COPY rulesEngine/.git rulesEngine/.git

# `installDist` comes from the `application` plugin already on this project. It produces
# build/install/sc-board-game-server/{bin,lib} — a launcher script plus every jar (verified
# locally: see this phase's "As implemented" note).
RUN cd server && ./gradlew --no-daemon installDist -x test

# ---- runtime stage -----------------------------------------------------------
FROM eclipse-temurin:24-jre AS runtime

# curl is required by bin/healthcheck (below) and is NOT assumed to ship in the base image by
# default — installed explicitly rather than gambling on it, then apt's lists are dropped so the
# layer doesn't carry them.
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl \
 && rm -rf /var/lib/apt/lists/*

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
