package scboardgame.server.persistence;

import engine.catalog.CatalogExporter;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.testcontainers.DockerClientFactory;
import scboardgame.server.host.Journal;

/**
 * The bridge that lets a test outside this package (today {@code host.GameHostConcurrencyTest}) run
 * its existing body against a real {@link PostgresJournal} without duplicating either the test or
 * {@link PostgresTestBase}'s Docker gate.
 *
 * <p>{@code PostgresTestBase} gates via an inherited static {@code @BeforeAll}, which only works for
 * a test class that <em>extends</em> it. A parameterized test whose parameters span both an
 * in-memory and a database backend cannot extend it: doing so would skip the in-memory case too on a
 * machine without Docker, silently losing coverage that has nothing to do with the database. So the
 * gate is applied per-invocation instead, inside {@link #postgresJournalOrSkip}, which aborts only
 * the parameter that actually needs Docker.
 */
public final class JournalBackends {

    private JournalBackends() {
    }

    /**
     * Provisions a fresh game in the shared test container, acquires its lease, and returns a
     * {@link PostgresJournal} writing to it.
     *
     * <p>Aborts the calling test as <b>skipped</b> — not failed — when Docker is unavailable, using
     * the same {@link Assumptions#assumeTrue} mechanism and the same wide {@code Throwable} net
     * {@code PostgresTestBase} uses, so a probing failure can never surface as anything but a skip.
     *
     * <p>Each call provisions a <em>new</em> {@code game} row rather than truncating, so several
     * invocations can share the one container without stepping on each other, and without this
     * helper needing to know anything about the caller's isolation strategy.
     *
     * <p><b>Isolation note.</b> Callers of this helper deliberately do <em>not</em> call {@code
     * PostgresTestBase.truncateSharedTables()} — they cannot, since they do not extend it, and they
     * must not, since truncating would destroy rows belonging to whatever DB-backed test class is
     * running alongside. Isolation comes from the fresh {@code game_id} per call instead, and every
     * query in {@link #verifyPersistedTotalOrder} is scoped to that id. This is safe as long as the
     * suite does not run test classes in parallel; JUnit parallel execution is off (no
     * {@code junit-platform.properties} enables it), and turning it on would additionally need this
     * helper's assumptions revisited, not just this comment.
     */
    public static Journal postgresJournalOrSkip(Journal.Seed seed) {
        Assumptions.assumeTrue(dockerAvailable(),
                "Docker is not available on this machine — skipping the PostgresJournal parameter "
                        + "(the in-memory parameter of this same test still runs)");
        Database db = PostgresTestBase.sharedDatabase();
        GameRegistry registry = new GameRegistry(db);
        UUID gameId = registry.create(seed, CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
        GameRegistry.Lease lease = registry.acquire(gameId).orElseThrow(() ->
                new IllegalStateException("a freshly created game must be acquirable"));
        return PostgresJournal.create(db, gameId, lease.seed(), lease.epoch());
    }

    /**
     * Re-checks a concurrency test's two properties <b>against the rows the database actually
     * holds</b>, not against the journal's in-memory mirror.
     *
     * <p>This exists because the mirror makes the Postgres parameter look verified when it is not.
     * {@code entriesFrom(0)} returns a {@code CopyOnWriteArrayList} that {@code PostgresJournal}
     * maintains itself, structurally identical to {@code InMemoryJournal}'s — so a concurrency test
     * asserting only against it would pass unchanged if every row landed at the wrong {@code seq},
     * or if no event row were ever written at all. The whole reason to run that test against this
     * backend is that the network-backed append is where a burned or duplicated seq would actually
     * come from, and that is only observable by reading the rows.
     *
     * <p>Asserts the same two properties the caller asserts in memory:
     * <ol>
     *   <li>{@code game_entry} ordered by {@code first_seq} forms one contiguous, non-overlapping
     *       run starting at 1 — each entry beginning exactly where the previous one's
     *       {@code event_count} ended;
     *   <li>{@code count(game_event)} equals {@code sum(game_entry.event_count)}, i.e. every event
     *       the entries claim was emitted is actually stored.
     * </ol>
     *
     * <p>A no-op for any journal that is not a {@link PostgresJournal}, so the caller can hand it
     * every parameter without branching.
     */
    public static void verifyPersistedTotalOrder(Journal journal) {
        if (!(journal instanceof PostgresJournal postgres)) {
            return;
        }
        UUID gameId = postgres.gameId();

        List<Long> firstSeqs = SqlProbe.queryLongs(
                "SELECT first_seq FROM game_entry WHERE game_id = ? ORDER BY first_seq", gameId);
        List<Long> eventCounts = SqlProbe.queryLongs(
                "SELECT event_count FROM game_entry WHERE game_id = ? ORDER BY first_seq", gameId);
        Assertions.assertFalse(firstSeqs.isEmpty(),
                "the concurrent drive must have persisted at least one entry row");

        long expected = 1;
        for (int i = 0; i < firstSeqs.size(); i++) {
            Assertions.assertEquals(expected, firstSeqs.get(i).longValue(),
                    "PERSISTED game_entry rows must be contiguous with no gaps or overlaps, even "
                            + "under concurrent submission — first break at row " + i);
            expected += eventCounts.get(i);
        }

        long storedEvents = SqlProbe.queryLong(
                "SELECT count(*) FROM game_event WHERE game_id = ?", gameId);
        Assertions.assertEquals(expected - 1, storedEvents,
                "count(game_event) must equal sum(game_entry.event_count) — the archive must hold "
                        + "every event its own entries claim were emitted");

        long lastSeq = SqlProbe.queryLong("SELECT last_seq FROM game WHERE id = ?", gameId);
        Assertions.assertEquals(expected - 1, lastSeq,
                "game.last_seq must have advanced to the end of the persisted seq run");

        List<Long> eventSeqs = SqlProbe.queryLongs(
                "SELECT seq FROM game_event WHERE game_id = ? ORDER BY seq", gameId);
        for (int i = 0; i < eventSeqs.size(); i++) {
            Assertions.assertEquals(i + 1L, eventSeqs.get(i).longValue(),
                    "PERSISTED event seqs must run 1..last_seq with nothing missing; first break at " + i);
        }
    }

    private static boolean dockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Throwable t) {
            return false;
        }
    }
}
