package scboardgame.server;

import engine.catalog.Catalog;
import engine.catalog.CatalogFixtures;
import engine.state.PlayerId;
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
 * <p>{@code main} defaults to port {@value #DEFAULT_PORT} (overridable via {@code args[0]}) and
 * prints each seat's bearer token plus the admin token to stdout once at startup — today's only way
 * a human/client obtains either, since there is no token-issuance endpoint in this phase.
 */
public final class ServerMain {

    /** The default listening port when none is given on the command line. */
    public static final int DEFAULT_PORT = 7070;

    private static final SecureRandom ADMIN_TOKEN_RANDOM = new SecureRandom();

    private ServerMain() {
    }

    public static void main(String[] args) {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_PORT;
        long seed = System.nanoTime();
        Running running = start(port, seed);

        System.out.println("sc-board-game-server: listening on port " + running.port());
        System.out.println("game id: " + running.gameId());
        running.seats().tokensByPlayer().forEach((player, token) ->
                System.out.println("seat token for \"" + player.leader() + "\": " + token));
        System.out.println("admin token (" + AdminHandlers.ADMIN_TOKEN_HEADER + "): " + running.adminToken());
    }

    /** Everything a caller (a test, or {@code main}) needs after startup. */
    public record Running(Javalin app, GameHostRegistry registry, String adminToken) {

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

        /** Stops the HTTP listener and shuts down the current {@link GameHost}'s writer thread. */
        public void stop() {
            app.stop();
            registry.current().host().close();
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
        Catalog catalog = CatalogFixtures.m1Stub();
        Bootstrap.Provisioned provisioned = Bootstrap.twoPlayerBaseGame(seed);
        Journal journal = new InMemoryJournal(
                new Journal.Seed(TreePVector.from(provisioned.seats()), provisioned.ruleset(), provisioned.seed()));
        GameHost host = new GameHost(catalog, provisioned.state(), journal);
        Seats seats = InMemorySeats.mint(provisioned.seats());
        String gameId = UUID.randomUUID().toString();
        GameHostRegistry registry = new GameHostRegistry(
                new GameHostRegistry.Session(host, seats, provisioned.seats(), provisioned.ruleset(), gameId));
        String adminToken = newAdminToken();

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

        return new Running(app, registry, adminToken);
    }

    /** 256 bits of {@link SecureRandom}, URL-safe base64-encoded — same shape/strength as a seat token (S3's {@code InMemorySeats}). */
    private static String newAdminToken() {
        byte[] bytes = new byte[32];
        ADMIN_TOKEN_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
