package scboardgame.server.persistence;

import com.fasterxml.jackson.databind.node.ArrayNode;
import engine.state.PlayerId;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Optional;
import java.util.UUID;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.codec.RulesetCodec;
import scboardgame.server.host.Journal;

/**
 * Owns the {@code game} row: provisioning it, acquiring the fencing lease on container start, and
 * stamping completion (persistence/plan.md P2 task 5, §5's manager contract).
 *
 * <p>The row is a shared boundary between two processes. A <b>manager</b> {@code INSERT}s it as
 * {@code PROVISIONING} and starts a container with {@code SCBG_GAME_ID}; the <b>container</b> then
 * {@link #acquire}s it — bumping {@code epoch}, flipping to {@code ACTIVE} — folds whatever {@code
 * game_entry} rows exist, and serves. Resume after a container dies is the identical sequence with
 * the same id; nothing here distinguishes "first start" from "restart", because in this deployment
 * model restart <em>is</em> the ordinary way a game continues (plan.md §1). {@link #create} exists
 * for the standalone/dev path where no manager is present and the container provisions its own game.
 */
public final class GameRegistry {

    private static final String INSERT_GAME = """
            INSERT INTO game (id, api_version, engine_version, server_version, catalog_schema_version,
                              players, ruleset, seed, epoch, status, last_seq)
            VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, 0, 'PROVISIONING', 0)
            """;

    /**
     * The lease acquisition (P2 task 5). One statement, so the epoch bump and the status flip cannot
     * interleave with another container doing the same thing: {@code UPDATE} takes a row lock, and
     * {@code RETURNING} hands back the value this container actually won.
     *
     * <p>{@code status = CASE WHEN 'PROVISIONING' THEN 'ACTIVE' ELSE status END} rather than a flat
     * {@code SET status = 'ACTIVE'} so a resume of an already-{@code ACTIVE} game is a no-op on the
     * status column; {@code started_at = COALESCE(started_at, now())} likewise keeps the <em>first</em>
     * start time across every subsequent restart, which is what a reader of the archive wants.
     *
     * <p>The {@code WHERE ... status IN ('PROVISIONING', 'ACTIVE')} is the load-bearing part: a
     * {@code COMPLETED} or {@code ABANDONED} game matches nothing, zero rows come back, and the
     * container refuses to start rather than appending past a finished game's final state.
     */
    private static final String ACQUIRE_LEASE = """
            UPDATE game
            SET epoch = epoch + 1,
                status = CASE WHEN status = 'PROVISIONING' THEN 'ACTIVE' ELSE status END,
                started_at = COALESCE(started_at, now())
            WHERE id = ? AND status IN ('PROVISIONING', 'ACTIVE')
            RETURNING epoch, players, ruleset, seed
            """;

    private static final String SELECT_STATUS = "SELECT status FROM game WHERE id = ?";

    /**
     * Terminal stamp, idempotent by its {@code WHERE status <> 'COMPLETED'}: a resumed container
     * that folds straight into an already-terminal state must not rewrite {@code ended_at} and
     * relabel when the game actually finished.
     */
    private static final String COMPLETE_GAME = """
            UPDATE game
            SET status = 'COMPLETED',
                ended_at = COALESCE(ended_at, now())
            WHERE id = ? AND status <> 'COMPLETED'
            """;

    private final Database db;

    public GameRegistry(Database db) {
        this.db = db;
    }

    /**
     * The container's fencing lease on a game (plan.md §4 hurdle 3). {@code epoch} is stamped on
     * every {@code game_entry} row this container writes and checked in every append's {@code WHERE}
     * clause, so a container that has been fenced out discovers it on its next write with no
     * heartbeat and no extra round trip.
     */
    public record Lease(UUID gameId, int epoch, Journal.Seed seed) {
    }

    /**
     * Writes a fresh {@code PROVISIONING} row and returns its id — what a manager does before
     * starting a container, and what a standalone container does for itself when {@code SCBG_GAME_ID}
     * is absent. Does <em>not</em> acquire the lease; call {@link #acquire} next, exactly as a
     * manager-provisioned game requires, so both paths converge on one code path immediately.
     */
    public UUID create(Journal.Seed seed, int catalogSchemaVersion, BuildInfo versions) {
        return create(UUID.randomUUID(), seed, catalogSchemaVersion, versions);
    }

    /**
     * As {@link #create(Journal.Seed, int, BuildInfo)}, but at a <b>caller-supplied id</b> — the
     * manager path (contracts.md §2.4). The manager generates a uuid, names it in the chart's {@code
     * SCBG_GAME_ID}, and records it in its own database <em>before</em> any container exists; the
     * container then writes the {@code game} row itself at that id on first start.
     *
     * <p>This is the reason the class header's "a manager INSERTs it and starts a container" is only
     * half the story now: the manager may INSERT the row, but it does not have to, and the simpler
     * arrangement — the container self-provisions from its own {@code SCBG_*} configuration — keeps
     * the manager out of this schema entirely. Both converge on {@link #acquire} immediately.
     *
     * @throws PersistenceException if a row already exists at {@code gameId}. That is the primary
     *         key rejecting a duplicate, and it is the correct outcome: the caller is expected to
     *         reach here only after {@link #statusOf} showed the id is unused.
     */
    public UUID create(UUID gameId, Journal.Seed seed, int catalogSchemaVersion, BuildInfo versions) {
        PersistenceException.wrapping("creating game row " + gameId, () -> db.inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(INSERT_GAME)) {
                statement.setObject(1, gameId);
                statement.setInt(2, OutboundJson.API_VERSION);
                statement.setString(3, versions.engineVersion());
                statement.setString(4, versions.serverVersion());
                statement.setInt(5, catalogSchemaVersion);
                statement.setString(6, encodePlayers(seed).toString());
                statement.setString(7, RulesetCodec.encode(seed.ruleset()).toString());
                statement.setLong(8, seed.seed());
                return statement.executeUpdate();
            }
        }));
        return gameId;
    }

    /**
     * Container startup: bump {@code epoch}, flip {@code PROVISIONING} to {@code ACTIVE}, stamp
     * {@code started_at} on the first start only, and return the resulting lease together with the
     * seed record the fold needs.
     *
     * @return empty if the game is {@code COMPLETED}/{@code ABANDONED} or does not exist at all —
     *         in both cases <b>the container must refuse to start</b>. Use {@link #statusOf} to
     *         build a diagnostic naming the game's actual status; appending past a finished game's
     *         final state is exactly what this guard exists to prevent.
     */
    public Optional<Lease> acquire(UUID gameId) {
        return PersistenceException.wrapping("acquiring lease on game " + gameId, () -> db.inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(ACQUIRE_LEASE)) {
                statement.setObject(1, gameId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.empty();
                    }
                    Journal.Seed seed = PostgresJournal.decodeSeed(
                            rows.getString("players"), rows.getString("ruleset"), rows.getLong("seed"));
                    return Optional.of(new Lease(gameId, rows.getInt("epoch"), seed));
                }
            }
        }));
    }

    /**
     * The game's current {@code status}, or empty if there is no such game. Exists purely so a
     * failed {@link #acquire} can be reported as "game X is COMPLETED" or "game X does not exist"
     * rather than an unhelpful "could not acquire" — the two call for completely different operator
     * responses.
     *
     * <p><b>This runs in its own transaction, so {@code acquire}-then-{@code statusOf} is a race.</b>
     * A status can change between the two calls, in which case the startup message names a status
     * that was not the one that actually caused the refusal. That is accepted deliberately: the value
     * is <em>diagnostic only</em> and never drives a decision — {@link #acquire} returning empty is
     * what refuses the start, and it does so on a single atomic statement. Widening this to share
     * {@code acquire}'s transaction would buy nothing but a more precise error string, at the cost of
     * making the acquire path carry a query it does not need on the success path.
     */
    public Optional<String> statusOf(UUID gameId) {
        return PersistenceException.wrapping("reading status of game " + gameId, () -> db.inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SELECT_STATUS)) {
                statement.setObject(1, gameId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(rows.getString("status")) : Optional.<String>empty();
                }
            }
        }));
    }

    /**
     * Stamps the game {@code COMPLETED} with an {@code ended_at}. <b>Idempotent</b>: calling it on an
     * already-{@code COMPLETED} game is a no-op, which matters because a container resumed onto an
     * already-terminal state would otherwise rewrite {@code ended_at} to the restart time on every
     * restart, quietly destroying the record of when the game actually ended.
     */
    public void complete(UUID gameId) {
        PersistenceException.wrapping("recording completion of game " + gameId, () -> db.inTransaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(COMPLETE_GAME)) {
                statement.setObject(1, gameId);
                return statement.executeUpdate();
            }
        }));
    }

    /** {@code players} as a JSON array of leader names, in seat order — the order is load-bearing for the fold. */
    private static ArrayNode encodePlayers(Journal.Seed seed) {
        ArrayNode array = OutboundJson.mapper().createArrayNode();
        for (PlayerId player : seed.players()) {
            array.add(player.leader());
        }
        return array;
    }
}
