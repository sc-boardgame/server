# db-init — who owns the games database schema

One `Job`, run once per database, before any game exists.

## The gap this closes

Game servers run Flyway **`validate`**, never `migrate`. The
[`sc-game-server`](../../charts/sc-game-server) chart sets `SCBG_DB_MIGRATE=false` and the manager's
[`contracts.md`](../../../manager/docs/implementation/contracts.md) §1.1 requires it, for a good
reason: every game shares one schema in one database, and games are created constantly and
concurrently, so a migration attached to a game release would be a race between however many games
happened to start at the same moment.

The consequence is that nothing in the normal deployment ever creates the schema — so **the first
game against an empty database fails at startup** with a Flyway validation error that says nothing
about a missing setup step. This Job is the missing owner.

## Run it

The namespace needs a `harbor-pull` image-pull secret — the Harbor project is private, and without
it the pod sits in `ImagePullBackOff` and the Job never completes, visible only as an `oc wait`
timeout. The game chart's `imagePullSecrets` names the same secret, so a namespace that can run
games already has it:

```sh
oc create secret docker-registry harbor-pull -n sc-games \
  --docker-server=registry.example.com \
  --docker-username='robot$sc-boardgame+sc-boardgame-ci' --docker-password=<robot secret>
```

Then:

```sh
# 1. Edit job.yaml: the image tag, and the database Service/name/secret if they differ.
oc apply -n sc-games -f job.yaml

# 2. Wait, and read the log — a Job that failed still leaves a Job object behind.
oc wait -n sc-games --for=condition=complete job/scbg-db-init --timeout=5m
oc logs -n sc-games job/scbg-db-init
```

Expected output ends with `schema migration complete`. On failure the container exits non-zero with
the Flyway error on stderr; `oc wait` times out rather than reporting success.

Re-running is safe — `migrate` against an already-current schema applies nothing — but the Job name
is fixed, so delete the completed one first:

```sh
oc delete job -n sc-games scbg-db-init
```

## What it actually runs

`scboardgame.server.persistence.SchemaMigrator`, invoked off the installed classpath:

```
java -cp '/opt/scboardgame/lib/*' scboardgame.server.persistence.SchemaMigrator
```

**Not** the image's entrypoint. That is `ServerMain`, which binds a port and blocks forever — a Job
running it would never complete, it would hang. `SchemaMigrator` opens the connection pool (which is
where Flyway runs, per `SCBG_DB_MIGRATE`), closes it, and exits with a status the Job can read. It
refuses to start unless `SCBG_PERSISTENCE=postgres` **and** `SCBG_DB_MIGRATE=true`, so a
misconfigured Job fails loudly instead of going green having quietly validated and done nothing.

The migrations themselves live inside the image, so the image tag you pin **is** the schema version
you get. Pin it deliberately; do not use a floating tag.

## When to run it again

- A new games database.
- After upgrading to a server version that adds a migration — run the Job at the **new** image tag
  *before* rolling games onto it, because a game container on the new image will `validate` against
  the old schema and refuse to start.

`SchemaMigratorTest` covers all three behaviours this depends on against a real PostgreSQL: an empty
database gets the schema, a second run is a no-op, and validating an unmigrated database fails.
