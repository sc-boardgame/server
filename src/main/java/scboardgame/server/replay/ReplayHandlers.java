package scboardgame.server.replay;

import com.fasterxml.jackson.databind.node.ObjectNode;
import engine.Engine;
import engine.EngineImpl;
import engine.catalog.Catalog;
import engine.state.Frame;
import engine.state.GameState;
import engine.state.PlayerId;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import scboardgame.server.bootstrap.AdminAuth;
import scboardgame.server.codec.OutboundJson;
import scboardgame.server.host.GameHostRegistry;
import scboardgame.server.host.Journal;

/**
 * {@code GET /admin/replay} says what there is to replay, {@code GET /admin/replay/{player}} is the
 * {@link Recording} of one seat. Behind the admin token, because every seat's hidden cards are here.
 */
public final class ReplayHandlers {

    public static final String PATH = "/admin/replay";

    private final GameHostRegistry registry;
    private final Engine engine;
    private final AdminAuth auth;
    private final boolean whole;

    /** @param whole false if the stored game goes on after what this process could play again */
    public ReplayHandlers(GameHostRegistry registry, Catalog catalog, AdminAuth auth, boolean whole) {
        this.registry = registry;
        this.engine = new EngineImpl(catalog);
        this.auth = auth;
        this.whole = whole;
    }

    public void register(JavalinDefaultRoutingApi routes) {
        routes.get(PATH, this::summary);
        routes.get(PATH + "/{player}", this::recording);
    }

    /**
     * {@code {"apiVersion", "format", "players": [...], "steps": n, "rounds": n, "winners": [...], "whole": bool}}.
     * {@code winners} is empty unless the game was played to its end.
     */
    private void summary(Context ctx) {
        auth.require(ctx);
        GameHostRegistry.Session session = registry.current();
        GameState state = session.host().currentState();
        ObjectNode body = OutboundJson.mapper().createObjectNode();
        body.put("apiVersion", OutboundJson.API_VERSION);
        body.put("format", Recording.FORMAT);
        body.set("players", OutboundJson.encode(session.players()));
        body.put("steps", session.host().journal().size());
        body.put("rounds", session.host().status().round());
        body.set("winners", OutboundJson.encode(
                !state.flow().stack().isEmpty() && state.flow().stack().getFirst() instanceof Frame.GameOverFrame over
                        ? over.winners() : List.of()));
        body.put("whole", whole);
        ctx.json(body);
    }

    private void recording(Context ctx) throws IOException {
        auth.require(ctx);
        GameHostRegistry.Session session = registry.current();
        Optional<PlayerId> seat = session.players().stream()
                .filter(player -> player.leader().equals(ctx.pathParam("player")))
                .findFirst();
        if (seat.isEmpty()) {
            ctx.status(404);
            return;
        }
        Journal journal = session.host().journal();
        ctx.contentType("application/json");
        Recording.write(engine, journal.seed(), journal.entriesFrom(1), seat.get(), ctx.outputStream());
    }
}
