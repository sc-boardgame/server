package scboardgame.server;

import engine.Engine;
import engine.EngineImpl;
import engine.catalog.Catalog;
import engine.catalog.CatalogExporter;
import engine.catalog.CatalogFixtures;
import engine.state.GameState;
import engine.state.PlayerId;
import engine.state.Ruleset;
import io.javalin.Javalin;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.pcollections.TreePVector;
import scboardgame.server.auth.InMemorySeats;
import scboardgame.server.auth.Seats;
import scboardgame.server.bootstrap.AdminHandlers;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameHostRegistry;
import scboardgame.server.host.InMemoryJournal;
import scboardgame.server.host.Journal;
import scboardgame.server.http.CommandHandler;
import scboardgame.server.http.HttpErrorHandling;
import scboardgame.server.http.ReadHandlers;
import scboardgame.server.http.ViewHandler;
import scboardgame.server.persistence.BuildInfo;
import scboardgame.server.persistence.CompletionRecorder;
import scboardgame.server.persistence.Database;
import scboardgame.server.persistence.GameRegistry;
import scboardgame.server.persistence.PersistenceConfig;
import scboardgame.server.persistence.PostgresJournal;
import scboardgame.server.stream.SseChannel;

/**
 * Entry point (S3, extended by S6): constructs one {@link GameHost} from {@link Bootstrap}, mints
 * one {@link Seats} token per seat, wires a Javalin app with the control endpoint ({@link
 * CommandHandler}), the read endpoints ({@link ReadHandlers}), and (S6) the admin/provisioning
 * endpoints ({@link AdminHandlers}), and starts listening. Framework code (Javalin/Jetty) is
 * confined to {@code http/}, {@code stream/}, and {@code bootstrap/}'s handler classes — this class
 * is the only place that imports both {@code io.javalin} and {@code scboardgame.server.host}/{@code
 * .bootstrap}, wiring them together without either package depending on the other.
 *
 * <p><b>Startup contract (S6 decision):</b> the server still starts <em>pre-provisioned</em> — the
 * S1–S5 behavior is unchanged, and every existing test that never touches an admin endpoint keeps
 * working exactly as before. {@link #start(int, long)} takes a port (0 = let the OS pick an
 * ephemeral one — what the HTTP tests use) and a startup {@code Rng} seed, provisions one
 * two-player base game from it (via {@code Bootstrap.twoPlayerBaseGame}), and returns a {@link
 * Running} handle. What's new in S6: that provisioned game is held behind a {@link
 * GameHostRegistry} rather than captured directly by every handler, so {@code POST
 * /admin/bootstrap} — gated behind a freshly-minted admin token, also exposed on {@link Running} —
 * can replace it with a brand-new one (built the same way {@code Bootstrap.twoPlayerBaseGame} is,
 * just from request-supplied {@code {players, ruleset, seed}} instead of a hardcoded roster) with
 * no server restart. {@link CommandHandler}/{@link ReadHandlers} resolve the registry fresh on
 * every request, so a bootstrap swap is visible to the very next one; {@link ViewHandler}/{@link
 * SseChannel} are <em>not</em> registry-aware yet (see {@link GameHostRegistry}'s own note) —a
 * documented, deliberately out-of-scope follow-up.
 *
 * <p>{@code main} defaults to port {@value #DEFAULT_PORT} and prints each seat's bearer token plus
 * the admin token to stdout once at startup — today's only way a human/client obtains either, since
 * there is no token-issuance endpoint in this phase.
 *
 * <p><b>Container configuration (P3).</b> Two values are settable by environment so a manager or
 * {@code docker-compose.yml} can configure a container without touching its command line: {@code
 * SCBG_PORT} (precedence {@code args[0]} &gt; {@code SCBG_PORT} &gt; {@value #DEFAULT_PORT} — see
 * {@link #resolvePort}) and {@code SCBG_ADMIN_TOKEN} (used verbatim if set and non-blank, so a
 * manager knows the token without scraping stdout; otherwise a fresh 256-bit token is minted exactly
 * as before — see {@link #resolveAdminToken}). Both resolution functions are pure and exercised
 * directly by {@code ServerMainConfigResolutionTest} without mutating the real process environment
 * (the same seam idiom as {@link PersistenceConfig#fromMap}).
 *
 * <p><b>Persistence (P2).</b> {@link PersistenceConfig#mode()} selects how the game is stored, and
 * {@link PersistenceConfig.Mode#MEMORY} — the default when {@code SCBG_PERSISTENCE} is unset — is
 * <em>byte-for-byte</em> the pre-P2 path: no pool, no {@code Database}, no persistence class
 * touched (asserted by {@code MemoryModeUnchangedTest}, not left to inspection). {@code POSTGRES}
 * resumes the game named by {@code SCBG_GAME_ID}, or provisions a fresh one when that is absent —
 * see {@link #startWithPostgres}.
 *
 * <h2>Seat tokens change across a restart — read this before filing a bug</h2>
 *
 * Seat bearer tokens are minted <b>fresh in every container</b> ({@code InMemorySeats.mint}, called
 * from this class's shared wiring on every start). A resumed game therefore rebuilds an identical
 * {@code GameState} and an identical {@code seq} run, but hands out <b>different seat tokens</b>: a
 * client still holding the previous container's token gets {@code 401} from its replacement and must
 * obtain a new one out of band. This is a deliberate, documented consequence of tokens being
 * in-process state rather than derived data — it is not a resume bug, and it is exactly the gap
 * ch. 7's {@code Seats} <em>interface</em> exists to let a manager close later by supplying stable
 * signed tokens instead. Nothing in the persistence layer needs to change for that.
 */
public final class ServerMain {

    /** The default listening port when none is given on the command line or {@code SCBG_PORT}. */
    public static final int DEFAULT_PORT = 7070;

    /** Container-facing port override (P3 task 3) — consulted only when {@code args} is empty. */
    private static final String PORT_ENV = "SCBG_PORT";

    /** Container-facing admin-token override (P3 task 3) — used verbatim when set and non-blank. */
    private static final String ADMIN_TOKEN_ENV = "SCBG_ADMIN_TOKEN";

    private static final SecureRandom ADMIN_TOKEN_RANDOM = new SecureRandom();

    private ServerMain() {
    }

    public static void main(String[] args) {
        int port = resolvePort(args, System.getenv(PORT_ENV));
        long seed = System.nanoTime();
        Running running = start(port, seed);

        System.out.println("sc-board-game-server: listening on port " + running.port());
        System.out.println("game id: " + running.gameId());
        running.seats().tokensByPlayer().forEach((player, token) ->
                System.out.println("seat token for \"" + player.leader() + "\": " + token));
        System.out.println("admin token (" + AdminHandlers.ADMIN_TOKEN_HEADER + "): " + running.adminToken());
    }

    /**
     * Everything a caller (a test, or {@code main}) needs after startup.
     *
     * @param database the connection pool in {@code POSTGRES} mode, or {@code null} in {@code
     *                 MEMORY}/{@code FILE} mode — where no pool was ever opened. Held only so
     *                 {@link #stop()} can close it; nothing else should reach for it.
     */
    public record Running(Javalin app, GameHostRegistry registry, String adminToken, Database database) {

        /** The actual bound port — meaningful even when {@code start} was called with {@code 0}. */
        public int port() {
            return app.port();
        }

        /** The currently live game's {@link GameHost} — the initial one, or whatever {@code POST /admin/bootstrap} last swapped in. */
        public GameHost host() {
            return registry.current().host();
        }

        /** The currently live game's minted seat tokens. */
        public Seats seats() {
            return registry.current().seats();
        }

        /** The currently live game's seat roster. */
        public List<PlayerId> players() {
            return registry.current().players();
        }

        /** The currently live game's id. */
        public String gameId() {
            return registry.current().gameId();
        }

        /**
         * Orderly shutdown, in the order that leaves a clean row behind (P2 task 9): stop accepting
         * HTTP first, then close the {@link GameHost} writer — whose own {@code awaitTermination}
         * drains commands already in flight rather than aborting them, so a command whose caller is
         * still waiting is committed, not lost — and only then close the pool the writer was
         * committing through. Closing the pool first would fail exactly those in-flight commits.
         *
         * <p>A SIGTERM'd container therefore leaves an {@code ACTIVE} row with a consistent {@code
         * last_seq} for its replacement to resume.
         */
        public void stop() {
            app.stop();
            registry.current().host().close();
            if (database != null) {
                database.close();
            }
        }
    }

    /**
     * Provisions a brand-new two-player base game (via {@link Bootstrap#twoPlayerBaseGame}), mints
     * seat tokens, wires every handler onto a fresh {@link Javalin} app, and starts listening.
     *
     * @param port    the port to bind, or {@code 0} for an OS-assigned ephemeral port
     * @param seed    the {@code Rng} seed the provisioned game starts from
     */
    public static Running start(int port, long seed) {
        return start(port, seed, SseChannel.DEFAULT_SUBSCRIBER_CAPACITY);
    }

    /**
     * As {@link #start(int, long)}, but with an explicit {@code sseSubscriberCapacity} — every SSE
     * connection's {@link scboardgame.server.host.Subscriber} queue size. Only real callers use the
     * 2-arg overload (production default, {@link SseChannel#DEFAULT_SUBSCRIBER_CAPACITY}); this one
     * exists so a test can force S4's overflow/drop-connection path deterministically with a tiny
     * capacity instead of waiting on genuine socket backpressure.
     */
    public static Running start(int port, long seed, int sseSubscriberCapacity) {
        return start(port, seed, sseSubscriberCapacity, PersistenceConfig.fromEnvironment());
    }

    /**
     * As {@link #start(int, long, int)}, but with an explicit {@link PersistenceConfig} instead of
     * one read from the process environment — the seam persistence tests use, since a JVM cannot
     * portably mutate its own environment. Production always goes through {@link
     * PersistenceConfig#fromEnvironment()}.
     *
     * <p><b>{@link PersistenceConfig.Mode#MEMORY} is the default and its path is byte-for-byte the
     * pre-P2 one</b> (persistence/plan.md §6 decision 5, P2 task 9): no {@code Database}, no pool, no
     * persistence class touched at all. Every pre-existing test goes through it, and {@code
     * MemoryModeUnchangedTest} asserts it rather than leaving it to inspection.
     */
    public static Running start(int port, long seed, int sseSubscriberCapacity, PersistenceConfig config) {
        Catalog catalog = CatalogFixtures.m1Stub();
        return switch (config.mode()) {
            // FILE shares MEMORY's wiring here: S6's DurableJournal is selected by the caller that
            // constructs a GameHost directly, never by ServerMain, and P2 deliberately does not
            // change that. Both are exactly today's behavior.
            case MEMORY, FILE -> startInMemory(port, seed, sseSubscriberCapacity, catalog);
            case POSTGRES -> startWithPostgres(port, seed, sseSubscriberCapacity, catalog, config);
        };
    }

    /** Today's behavior, unchanged and untouched by P2. */
    private static Running startInMemory(int port, long seed, int sseSubscriberCapacity, Catalog catalog) {
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(seed);
        Journal journal = new InMemoryJournal(
                new Journal.Seed(TreePVector.from(provisioned.seats()), provisioned.ruleset(), provisioned.seed()));
        GameHost host = new GameHost(catalog, provisioned.state(), journal);
        return wire(port, sseSubscriberCapacity, catalog, host,
                provisioned.seats(), provisioned.ruleset(), UUID.randomUUID().toString(), null);
    }

    /**
     * The P2 resume-or-provision path (task 9). Startup order is fixed and each step fails the whole
     * startup rather than continuing into a server that cannot persist:
     *
     * <pre>
     * Database.open  ->  registry.acquire  ->  journal load/create  ->  GameHost  ->  Javalin
     * </pre>
     *
     * <ul>
     *   <li><b>{@code SCBG_GAME_ID} present</b> — acquire the lease, {@code PostgresJournal.load}
     *       folds every existing {@code game_entry} row, and the {@code GameHost} is built from the
     *       folded state. This is the container-restart path, which in this deployment model is the
     *       <em>ordinary</em> way a game continues, not an exceptional recovery.
     *   <li><b>{@code SCBG_GAME_ID} absent</b> — provision a fresh game ({@code
     *       Bootstrap.twoPlayerBaseGame}), write its row, acquire, and start empty. This is what
     *       {@code docker compose up} does.
     * </ul>
     *
     * <p><b>Refusing to start is a feature.</b> A {@code COMPLETED} game returns no lease and this
     * throws, naming the actual status — a container must never append past a finished game's final
     * state (plan.md P2 task 5).
     */
    private static Running startWithPostgres(int port, long seed, int sseSubscriberCapacity,
                                             Catalog catalog, PersistenceConfig config) {
        Database db = Database.open(config);
        try {
            GameRegistry registry = new GameRegistry(db);
            Engine engine = new EngineImpl(catalog);

            UUID gameId;
            Bootstrap.Provisioned fresh = null;
            if (config.gameId().isPresent()) {
                gameId = config.gameId().get();
            } else {
                fresh = Bootstrap.twoPlayerBaseGame(seed);
                Journal.Seed freshSeed = new Journal.Seed(
                        TreePVector.from(fresh.seats()), fresh.ruleset(), fresh.seed());
                gameId = registry.create(freshSeed, CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
            }

            GameRegistry.Lease lease = registry.acquire(gameId).orElseThrow(() -> new IllegalStateException(
                    "refusing to start: game " + gameId + " cannot be acquired — its status is "
                            + registry.statusOf(gameId).orElse("<no such game>")
                            + ", and only PROVISIONING or ACTIVE games may be served. A container must "
                            + "never append past a finished game's final state."));

            GameState initial;
            PostgresJournal journal;
            if (fresh != null) {
                initial = fresh.state();
                journal = PostgresJournal.create(db, gameId, lease.seed(), lease.epoch());
            } else {
                PostgresJournal.Loaded loaded = PostgresJournal.load(db, gameId, engine, lease.epoch());
                initial = loaded.current();
                journal = loaded.journal();
            }

            GameHost host = new GameHost(catalog, engine, initial, journal);
            new CompletionRecorder(registry, gameId).installOn(host);

            List<PlayerId> seats = List.copyOf(lease.seed().players());
            return wire(port, sseSubscriberCapacity, catalog, host,
                    seats, lease.seed().ruleset(), gameId.toString(), db);
        } catch (RuntimeException e) {
            // Never leave a pool open behind a startup that failed; and never start a server that
            // cannot persist — the caller sees a diagnosable failure instead.
            db.close();
            throw new IllegalStateException(
                    "failed to start against PostgreSQL (" + config + "): " + e.getMessage(), e);
        }
    }

    /**
     * The wiring every mode shares once it has a {@link GameHost} — identical in every mode, so the
     * persistence branch above cannot accidentally diverge from the in-memory one on anything but
     * where the {@code GameHost} came from.
     *
     * @param db the pool to close on shutdown, or {@code null} in {@code MEMORY}/{@code FILE} mode
     */
    private static Running wire(int port, int sseSubscriberCapacity, Catalog catalog, GameHost host,
                                List<PlayerId> players, Ruleset ruleset, String gameId, Database db) {
        Seats seats = InMemorySeats.mint(players);
        GameHostRegistry registry = new GameHostRegistry(
                new GameHostRegistry.Session(host, seats, players, ruleset, gameId));
        String adminToken = resolveAdminToken(System.getenv(ADMIN_TOKEN_ENV));

        // Javalin 7's routing surface is `JavalinConfig.routes` (a `JavalinDefaultRoutingApi`),
        // reached only from inside `Javalin.create(config -> ...)` — not chained off the
        // `Javalin` instance itself as in the 5.x/6.x line.
        Javalin app = Javalin.create(config -> {
            new CommandHandler(registry).register(config.routes);
            new ReadHandlers(registry).register(config.routes);
            new ViewHandler(host, seats).register(config.routes);
            new SseChannel(host, seats, sseSubscriberCapacity).register(config.routes);
            new AdminHandlers(registry, catalog, adminToken).register(config.routes);
            HttpErrorHandling.register(config.routes);
        });
        app.start(port);

        return new Running(app, registry, adminToken, db);
    }

    /**
     * Port precedence (P3 task 3): {@code args[0]} overrides {@code SCBG_PORT}, which overrides
     * {@link #DEFAULT_PORT}. A blank/absent {@code envPort} is treated as absent rather than as a
     * parse error, since an empty string is how some container orchestration surfaces "unset."
     *
     * <p>Pure and total over its inputs (never touches {@link System#getenv()} itself) so it can be
     * exercised directly by {@code ServerMainConfigResolutionTest} without mutating the process
     * environment.
     *
     * @throws NumberFormatException if {@code args[0]} or {@code envPort} is non-blank and not a
     *         valid integer — the same failure mode {@code Integer.parseInt(args[0])} always had.
     */
    static int resolvePort(String[] args, String envPort) {
        if (args.length > 0) {
            return Integer.parseInt(args[0]);
        }
        if (envPort != null && !envPort.isBlank()) {
            return Integer.parseInt(envPort.trim());
        }
        return DEFAULT_PORT;
    }

    /**
     * Admin-token precedence (P3 task 3): {@code SCBG_ADMIN_TOKEN}, used verbatim, if set and
     * non-blank — a manager then knows the token without scraping stdout — otherwise a freshly
     * minted token exactly as before P3. A blank env value is treated as absent (never returned as
     * the token) so a misconfigured-but-present empty variable can't silently weaken auth to "no
     * token required in practice."
     *
     * <p>Pure over its input for the same test-seam reason as {@link #resolvePort}.
     */
    static String resolveAdminToken(String envToken) {
        if (envToken != null && !envToken.isBlank()) {
            return envToken;
        }
        return mintAdminToken();
    }

    /** 256 bits of {@link SecureRandom}, URL-safe base64-encoded — same shape/strength as a seat token (S3's {@code InMemorySeats}). */
    private static String mintAdminToken() {
        byte[] bytes = new byte[32];
        ADMIN_TOKEN_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
