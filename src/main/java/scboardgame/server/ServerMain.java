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
import io.javalin.config.JavalinConfig;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.pcollections.TreePVector;
import scboardgame.server.auth.InMemorySeats;
import scboardgame.server.auth.InjectedSeats;
import scboardgame.server.auth.Seats;
import scboardgame.server.bootstrap.AdminAuth;
import scboardgame.server.bootstrap.AdminHandlers;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.bootstrap.GameConfig;
import scboardgame.server.bugreport.BugReportConfig;
import scboardgame.server.bugreport.BugReportHandler;
import scboardgame.server.chat.ChatHandler;
import scboardgame.server.chat.ChatRoom;
import scboardgame.server.chat.ChatStore;
import scboardgame.server.clock.ClockHandler;
import scboardgame.server.clock.GameClocks;
import scboardgame.server.host.Activity;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.GameHostRegistry;
import scboardgame.server.host.InMemoryJournal;
import scboardgame.server.host.Journal;
import scboardgame.server.http.CommandHandler;
import scboardgame.server.http.HttpErrorHandling;
import scboardgame.server.http.ReadHandlers;
import scboardgame.server.http.RequestLimit;
import scboardgame.server.http.ViewHandler;
import scboardgame.server.persistence.ArchivedGame;
import scboardgame.server.persistence.BuildInfo;
import scboardgame.server.persistence.CompletionRecorder;
import scboardgame.server.persistence.Database;
import scboardgame.server.persistence.GameRegistry;
import scboardgame.server.persistence.PersistenceConfig;
import scboardgame.server.persistence.PostgresJournal;
import scboardgame.server.persistence.StoredChat;
import scboardgame.server.replay.ReplayHandlers;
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
 * <p><b>Bug reporting.</b> {@link BugReportHandler} adds {@code GET /api/bug-report/config} and
 * {@code POST /api/bug-report}, which file a GitHub issue carrying the reporter's freetext plus the
 * server's own journal and state. It is <em>off</em> unless {@code SC_BUGREPORT_GITHUB_REPO} and
 * {@code SC_BUGREPORT_GITHUB_TOKEN} are both set ({@link BugReportConfig}), which is the state
 * every test and every dev loop runs in — an unconfigured server registers the routes, answers
 * {@code enabled:false}/503, opens no HTTP client and holds no credential. Both paths live under
 * {@code /api/*}, so they are inside {@link #configureCors}'s scoped rule and reachable from a
 * browser client on an allowed origin; neither is under {@code /admin/*}.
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

    /**
     * How long a browser may cache a {@code /api/*} preflight. Ten minutes: long enough that the
     * command endpoint is not preflighted on every move, short enough that changing a release's
     * allowed origins takes effect within a coffee break rather than a browser restart.
     */
    private static final int CORS_PREFLIGHT_MAX_AGE_SECONDS = 600;

    private ServerMain() {
    }

    public static void main(String[] args) {
        int port = resolvePort(args, System.getenv(PORT_ENV));
        long seed = System.nanoTime();
        Running running = start(port, seed);

        System.out.println("sc-board-game-server: listening on port " + running.port());
        System.out.println("game id: " + running.gameId());
        printSeatTokens(running);
        System.out.println("admin token (" + AdminHandlers.ADMIN_TOKEN_HEADER + "): "
                + adminTokenToPrint(System.getenv(ADMIN_TOKEN_ENV), running.adminToken()));
    }

    /** A token the caller chose is not repeated: logs are kept, and it opens every seat. */
    static String adminTokenToPrint(String configured, String token) {
        return configured != null && !configured.isBlank() ? "set by " + ADMIN_TOKEN_ENV : token;
    }

    /**
     * Prints one seat token per line — <b>unless the tokens were injected</b>.
     *
     * <p>When a manager supplied the tokens ({@code SCBG_SEAT_TOKENS}) it already holds them, has no
     * mechanism for scraping this stream, and container logs are the wrong place for a bearer
     * credential that authorizes a whole seat (contracts.md §2.2). Printing them there would put
     * every player's credential into whatever aggregates the cluster's logs, permanently, for no
     * reader who needs it.
     *
     * <p>Tokens the server minted itself still print, because stdout is the <em>only</em> channel
     * the {@code ./gradlew run} and {@code docker compose} flows have for getting them to a human.
     */
    private static void printSeatTokens(Running running) {
        if (running.seatTokensInjected()) {
            System.out.println("seat tokens: injected via " + GameConfig.SEAT_TOKENS
                    + " — not printed (the caller that supplied them already has them)");
            return;
        }
        running.seats().tokensByPlayer().forEach((player, token) ->
                System.out.println("seat token for \"" + player.leader() + "\": " + token));
    }

    /**
     * Everything a caller (a test, or {@code main}) needs after startup.
     *
     * @param database the connection pool in {@code POSTGRES} mode, or {@code null} in {@code
     *                 MEMORY}/{@code FILE} mode — where no pool was ever opened. Held only so
     *                 {@link #stop()} can close it; nothing else should reach for it.
     */
    public record Running(Javalin app, GameHostRegistry registry, GameClocks clocks, String adminToken, Database database,
                          boolean seatTokensInjected) {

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
            clocks.close();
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
        return start(port, seed, sseSubscriberCapacity,
                PersistenceConfig.fromEnvironment(), GameConfig.fromEnvironment());
    }

    /**
     * As {@link #start(int, long, int, PersistenceConfig, GameConfig)} with the game configuration
     * read from the environment — kept so the many existing callers that only ever varied
     * persistence do not have to name a {@link GameConfig} they do not care about.
     */
    public static Running start(int port, long seed, int sseSubscriberCapacity, PersistenceConfig config) {
        return start(port, seed, sseSubscriberCapacity, config, GameConfig.fromEnvironment());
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
    public static Running start(int port, long seed, int sseSubscriberCapacity,
                                PersistenceConfig config, GameConfig game) {
        return start(port, seed, sseSubscriberCapacity, config, game, BugReportConfig.fromEnvironment());
    }

    /**
     * As {@link #start(int, long, int, PersistenceConfig, GameConfig)}, but with an explicit {@link
     * BugReportConfig} instead of one read from the process environment — the seam the bug-report
     * tests use to point the GitHub client at a local stub, so no test can ever file an issue in a
     * real repository. Production always goes through {@link BugReportConfig#fromEnvironment()},
     * which yields the disabled state unless {@code SC_BUGREPORT_GITHUB_REPO} and {@code
     * SC_BUGREPORT_GITHUB_TOKEN} are both set.
     */
    public static Running start(int port, long seed, int sseSubscriberCapacity,
                                PersistenceConfig config, GameConfig game, BugReportConfig bugReport) {
        Catalog catalog = CatalogFixtures.m1Stub();
        return switch (config.mode()) {
            // FILE shares MEMORY's wiring here: S6's DurableJournal is selected by the caller that
            // constructs a GameHost directly, never by ServerMain, and P2 deliberately does not
            // change that. Both are exactly today's behavior.
            case MEMORY, FILE -> startInMemory(port, seed, sseSubscriberCapacity, catalog, game, bugReport);
            case POSTGRES ->
                    startWithPostgres(port, seed, sseSubscriberCapacity, catalog, config, game, bugReport);
        };
    }

    /**
     * Today's behavior when {@code game} carries no overrides — byte-for-byte, which {@code
     * MemoryModeUnchangedTest} asserts. With overrides it provisions the configured roster instead,
     * so a container can serve a real game without a database at all (useful for a smoke test, and
     * the path the chart's {@code database.enabled=false} renders).
     */
    private static Running startInMemory(int port, long seed, int sseSubscriberCapacity,
                                         Catalog catalog, GameConfig game, BugReportConfig bugReport) {
        Bootstrap.Provisioned provisioned = provision(game, seed);
        Journal journal = new InMemoryJournal(
                new Journal.Seed(TreePVector.from(provisioned.seats()), provisioned.ruleset(), provisioned.seed()));
        GameHost host = new GameHost(catalog, provisioned.state(), journal);
        return wire(port, sseSubscriberCapacity, catalog, host,
                provisioned.seats(), provisioned.ruleset(), UUID.randomUUID().toString(), null, game, bugReport, true, ChatStore.NONE);
    }

    /**
     * The one place "did the environment name a game?" is answered, so the in-memory and Postgres
     * paths cannot drift into two different notions of what a configured game is.
     *
     * @param fallbackSeed used only when no seed was configured — {@code System.nanoTime()} from
     *                     {@code main}, or a fixed value from a test that wants determinism.
     */
    private static Bootstrap.Provisioned provision(GameConfig game, long fallbackSeed) {
        if (!game.hasGameOverrides()) {
            return Bootstrap.twoPlayerBaseGame(fallbackSeed);
        }
        return Bootstrap.fromConfig(
                game.players().orElseThrow(),
                game.ruleset().orElseThrow(),
                game.seed().orElse(fallbackSeed));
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
                                             Catalog catalog, PersistenceConfig config, GameConfig game,
                                             BugReportConfig bugReport) {
        Database db = Database.open(config);
        try {
            GameRegistry registry = new GameRegistry(db);
            Engine engine = new EngineImpl(catalog);
            if (game.replayOnly()) {
                return startReplay(port, sseSubscriberCapacity, catalog, db, engine, config, game);
            }

            UUID gameId;
            Bootstrap.Provisioned fresh = null;
            if (config.gameId().isPresent()) {
                gameId = config.gameId().get();
                // CREATE-OR-RESUME. Before this existed, a present SCBG_GAME_ID meant "resume", and
                // an id with no row meant `acquire` returned empty and the container refused to
                // start — so a manager that generated an id and handed it to a fresh container got
                // a server that would not boot. It now writes the row itself at that id, from its
                // own configuration, which is the arrangement contracts.md §2.4 prefers precisely
                // because it keeps the manager out of this schema.
                if (registry.statusOf(gameId).isEmpty()) {
                    fresh = provision(game, seed);
                    Journal.Seed freshSeed = new Journal.Seed(
                            TreePVector.from(fresh.seats()), fresh.ruleset(), fresh.seed());
                    registry.create(gameId, freshSeed, CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
                }
            } else {
                fresh = provision(game, seed);
                Journal.Seed freshSeed = new Journal.Seed(
                        TreePVector.from(fresh.seats()), fresh.ruleset(), fresh.seed());
                gameId = registry.create(freshSeed, CatalogExporter.CATALOG_SCHEMA_VERSION, BuildInfo.load());
            }

            GameRegistry.Lease lease = registry.acquire(gameId).orElseThrow(() -> new IllegalStateException(
                    "refusing to start: game " + gameId + " cannot be acquired — its status is "
                            + registry.statusOf(gameId).orElse("<no such game>")
                            + ", and only PROVISIONING or ACTIVE games may be served. A container must "
                            + "never append past a finished game's final state."));

            // The row wins on a resume — it is the game that actually exists, and the fold depends
            // on its seat order. But a row that disagrees with this container's configuration means
            // the manager and the database have drifted, and serving it anyway would hand players a
            // roster nobody asked for while every dashboard reported success. Refuse instead.
            requireConfigMatchesRow(gameId, game, lease, fresh != null);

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
                    seats, lease.seed().ruleset(), gameId.toString(), db, game, bugReport, true, new StoredChat(db, gameId));
        } catch (RuntimeException e) {
            // Never leave a pool open behind a startup that failed; and never start a server that
            // cannot persist — the caller sees a diagnosable failure instead.
            db.close();
            throw new IllegalStateException(
                    "failed to start against PostgreSQL (" + config + "): " + e.getMessage(), e);
        }
    }

    /**
     * Serves a stored game to be watched ({@link GameConfig#REPLAY_ONLY}): no lease, and a journal in
     * memory, so nothing that happens here reaches the stored game.
     */
    private static Running startReplay(int port, int sseSubscriberCapacity, Catalog catalog, Database db,
                                       Engine engine, PersistenceConfig config, GameConfig game) {
        UUID gameId = config.gameId().orElseThrow(() ->
                new IllegalStateException(GameConfig.REPLAY_ONLY + " needs SCBG_GAME_ID"));
        ArchivedGame archived = ArchivedGame.load(db, gameId, engine);
        Journal journal = new InMemoryJournal(archived.seed());
        archived.entries().forEach(entry -> journal.append(entry.firstSeq(), entry.command(), entry.events()));
        GameHost host = new GameHost(catalog, engine, archived.last(), journal);
        return wire(port, sseSubscriberCapacity, catalog, host, List.copyOf(archived.seed().players()),
                archived.seed().ruleset(), gameId.toString(), db, game, BugReportConfig.disabled(), archived.whole(), ChatStore.NONE);
    }

    /**
     * The wiring every mode shares once it has a {@link GameHost} — identical in every mode, so the
     * persistence branch above cannot accidentally diverge from the in-memory one on anything but
     * where the {@code GameHost} came from.
     *
     * @param db    the pool to close on shutdown, or {@code null} in {@code MEMORY}/{@code FILE} mode
     * @param whole false if {@code host} holds only the beginning of a stored game
     */
    private static Running wire(int port, int sseSubscriberCapacity, Catalog catalog, GameHost host,
                                List<PlayerId> players, Ruleset ruleset, String gameId, Database db,
                                GameConfig game, BugReportConfig bugReport, boolean whole, ChatStore chatStore) {
        boolean injected = game.seatTokens().isPresent();
        Seats seats = injected
                ? InjectedSeats.of(game.seatTokens().orElseThrow())
                : InMemorySeats.mint(players);
        GameHostRegistry registry = new GameHostRegistry(
                new GameHostRegistry.Session(host, seats, players, ruleset, gameId));
        String adminToken = resolveAdminToken(System.getenv(ADMIN_TOKEN_ENV));
        GameClocks clocks = new GameClocks(host, players, game.clocks(), seats::isAi, new SecureRandom(),
                Clock.systemUTC(), host::show);

        // Javalin 7's routing surface is `JavalinConfig.routes` (a `JavalinDefaultRoutingApi`),
        // reached only from inside `Javalin.create(config -> ...)` — not chained off the
        // `Javalin` instance itself as in the 5.x/6.x line.
        SseChannel events = new SseChannel(host, seats, sseSubscriberCapacity).greeting(clocks::greet);
        Activity activity = new Activity(Clock.systemUTC(), events::watched);
        events.farewell(activity::noticed);
        host.onCommit(_ -> activity.noticed());
        ChatRoom chat = new ChatRoom(Clock.systemUTC(), message -> {
            activity.noticed();
            host.say(message);
        }, chatStore);
        Javalin app = Javalin.create(config -> {
            configureCors(config, game);
            new RequestLimit(seats, System::nanoTime).register(config.routes);
            new CommandHandler(registry, clocks).register(config.routes);
            new ReadHandlers(registry, clocks).register(config.routes);
            new ViewHandler(host, seats).register(config.routes);
            events.register(config.routes);
            new ChatHandler(chat, seats).register(config.routes);
            AdminAuth auth = new AdminAuth(adminToken);
            new ClockHandler(clocks, seats, auth, activity).register(config.routes);
            new AdminHandlers(registry, catalog, auth, events::disconnect).register(config.routes);
            new ReplayHandlers(registry, catalog, auth, whole).register(config.routes);
            // Registry-resolved like the command/read handlers, so a report always describes the
            // game that is live right now rather than whichever one started the process.
            BugReportHandler.from(registry, bugReport).register(config.routes);
            HttpErrorHandling.register(config.routes);
        });
        app.start(port);
        clocks.start();

        return new Running(app, registry, clocks, adminToken, db, injected);
    }

    /**
     * Installs Javalin's bundled CORS plugin, scoped to {@code /api/*}, when — and only when —
     * {@code SCBG_CORS_ALLOWED_ORIGINS} named at least one origin. Unset means the plugin is never
     * registered at all, which is today's behavior exactly: no preflight answer, no CORS headers,
     * nothing on the wire changes.
     *
     * <p>Three properties are deliberate rather than incidental (contracts.md §2.3):
     *
     * <ul>
     *   <li><b>{@code /api/*}, not {@code *}.</b> {@code /admin/*} must never carry a CORS header:
     *       the admin token provisions games and mints seats, and it has no business being usable
     *       from a page the browser happened to load. The path is the whole reason this uses a
     *       scoped rule rather than the plugin's default.
     *   <li><b>Explicit hosts, never {@code anyHost()}.</b> The API is credentialed by an {@code
     *       Authorization} header, so a wildcard origin would let any page drive a leaked seat
     *       token. {@link GameConfig} already rejects a literal {@code *} in the variable.
     *   <li><b>{@code allowCredentials} stays false.</b> That flag is about <em>cookies</em>, which
     *       this API does not use. Turning it on would buy nothing and would additionally forbid
     *       several fallbacks; a cross-origin {@code Authorization} header works without it,
     *       because it travels as an ordinary request header cleared by the preflight.
     * </ul>
     *
     * <p>The SSE feed at {@code /api/events} is inside the scoped path on purpose. It is the
     * endpoint most likely to be forgotten, and when it is missed the symptom is not an error —
     * the stream simply never starts.
     */
    private static void configureCors(JavalinConfig config, GameConfig game) {
        if (!game.corsEnabled()) {
            return;
        }
        config.bundledPlugins.enableCors(cors -> cors.addRule(rule -> {
            rule.path = "/api/*";
            rule.allowCredentials = false;
            game.corsAllowedOrigins().forEach(rule::allowHost);
            // Both are read by the reconnect/resume path, and both are non-simple headers a
            // cross-origin reader cannot see unless they are exposed explicitly.
            rule.exposeHeader("Last-Event-ID");
            rule.exposeHeader("Content-Type");
            rule.maxAge = CORS_PREFLIGHT_MAX_AGE_SECONDS;
        }));
    }

    /**
     * Fails startup when the {@code game} row disagrees with this container's configuration.
     *
     * <p>Skipped when this container just created the row ({@code justCreated}), because it wrote
     * the row from that very configuration — comparing them would only be able to catch a bug in
     * the round trip, and the encode/decode path already has its own tests.
     *
     * <p>On a genuine resume the row is authoritative: seat order is load-bearing for the fold, so
     * the container serves what the row says regardless. The check exists because serving it
     * <em>silently</em> is the problem — a manager that thinks game X has four seats while the row
     * says two will hand out two seat tokens that 401 and two that work, and nothing in the system
     * will say why.
     */
    private static void requireConfigMatchesRow(UUID gameId, GameConfig game,
                                                GameRegistry.Lease lease, boolean justCreated) {
        if (justCreated || !game.hasGameOverrides()) {
            return;
        }
        List<PlayerId> configured = game.players().orElseThrow();
        List<PlayerId> stored = List.copyOf(lease.seed().players());
        if (configured.equals(stored)) {
            return;
        }
        throw new IllegalStateException(
                "refusing to start: game " + gameId + " already exists with a different roster. "
                        + GameConfig.PLAYERS + " says " + configured.stream().map(PlayerId::leader).toList()
                        + " but the game row says " + stored.stream().map(PlayerId::leader).toList()
                        + ". The row is what the journal was folded against, so it cannot be "
                        + "overridden; either point SCBG_GAME_ID at the right game or fix the "
                        + "configuration that produced this roster.");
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
