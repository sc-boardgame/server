package scboardgame.server;

import engine.catalog.Catalog;
import engine.catalog.CatalogFixtures;
import engine.state.PlayerId;
import io.javalin.Javalin;
import java.util.List;
import java.util.UUID;
import org.pcollections.TreePVector;
import scboardgame.server.auth.InMemorySeats;
import scboardgame.server.auth.Seats;
import scboardgame.server.bootstrap.Bootstrap;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.InMemoryJournal;
import scboardgame.server.host.Journal;
import scboardgame.server.http.CommandHandler;
import scboardgame.server.http.HttpErrorHandling;
import scboardgame.server.http.ReadHandlers;
import scboardgame.server.http.ViewHandler;
import scboardgame.server.stream.SseChannel;

/**
 * Entry point (S3): constructs one {@link GameHost} from {@link Bootstrap}, mints one {@link
 * Seats} token per seat, wires a Javalin app with the control endpoint ({@link CommandHandler})
 * and the read endpoints ({@link ReadHandlers}), and starts listening. Framework code
 * (Javalin/Jetty) is confined to {@code http/} (and, later, {@code stream/}) — this class is the
 * only place that imports both {@code io.javalin} and {@code scboardgame.server.host}/{@code
 * .bootstrap}, wiring them together without either package depending on the other.
 *
 * <p><b>Startup contract:</b> {@link #start(int, long)} takes a port (0 = let the OS pick an
 * ephemeral one — what the HTTP tests use) and an {@code Rng} seed (the only bootstrap knob today,
 * per {@code Bootstrap.twoPlayerBaseGame}), and returns a {@link Running} handle exposing the
 * actual bound port, the {@link GameHost}, the minted {@link Seats}, the seat roster, and the
 * game id. There is no {@code POST /admin/bootstrap} yet (S6): the one game this process serves is
 * provisioned once, at startup, exactly as S1 always intended this seam to work.
 *
 * <p>{@code main} defaults to port {@value #DEFAULT_PORT} (overridable via {@code args[0]}) and
 * prints each seat's bearer token to stdout once at startup — today's only way a human/client
 * obtains one, since there is no token-issuance endpoint in this phase.
 */
public final class ServerMain {

    /** The default listening port when none is given on the command line. */
    public static final int DEFAULT_PORT = 7070;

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
    }

    /** Everything a caller (a test, or {@code main}) needs after startup. */
    public record Running(Javalin app, GameHost host, Seats seats, List<PlayerId> players, String gameId) {

        /** The actual bound port — meaningful even when {@code start} was called with {@code 0}. */
        public int port() {
            return app.port();
        }

        /** Stops the HTTP listener and shuts down the {@link GameHost}'s writer thread. */
        public void stop() {
            app.stop();
            host.close();
        }
    }

    /**
     * Provisions a brand-new two-player base game (via {@link Bootstrap#twoPlayerBaseGame}), mints
     * seat tokens, wires every S3 handler onto a fresh {@link Javalin} app, and starts listening.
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

        // Javalin 7's routing surface is `JavalinConfig.routes` (a `JavalinDefaultRoutingApi`),
        // reached only from inside `Javalin.create(config -> ...)` — not chained off the
        // `Javalin` instance itself as in the 5.x/6.x line.
        Javalin app = Javalin.create(config -> {
            new CommandHandler(host, seats).register(config.routes);
            new ReadHandlers(host, seats, provisioned.seats(), gameId, provisioned.ruleset()).register(config.routes);
            new ViewHandler(host, seats).register(config.routes);
            new SseChannel(host, seats, sseSubscriberCapacity).register(config.routes);
            HttpErrorHandling.register(config.routes);
        });
        app.start(port);

        return new Running(app, host, seats, provisioned.seats(), gameId);
    }
}
