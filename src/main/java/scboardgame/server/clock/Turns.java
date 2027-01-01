package scboardgame.server.clock;

import engine.state.PlayerId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import scboardgame.server.auth.CommandActor;
import scboardgame.server.host.GameHost;
import scboardgame.server.host.Journal;

/** Whom the game waits for, for telling players who are not there. */
final class Turns {

    private final GameHost host;
    private final List<PlayerId> seats;
    private long seen = -1;
    private Map<PlayerId, OptionalLong> turns = Map.of();

    Turns(GameHost host, List<PlayerId> seats) {
        this.host = host;
        this.seats = List.copyOf(seats);
    }

    /**
     * The seats the game waits for, each with the number of its turn, or empty once the seat has made a
     * move in it. The number is another one for every turn of a seat and comes from the journal, so it is
     * the same after a restart: the seq of the first move the others made since the seat's own last one,
     * or 0 if nobody made one yet.
     */
    synchronized Map<PlayerId, OptionalLong> now() {
        long watermark = host.watermark();
        if (watermark != seen) {
            List<Journal.Entry> entries = host.journal().entriesFrom(1);
            Map<PlayerId, OptionalLong> found = new LinkedHashMap<>();
            for (PlayerId seat : seats) {
                if (RandomMoves.toMove(host.legalCommands(seat))) {
                    found.put(seat, turnOf(seat, entries));
                }
            }
            turns = found;
            seen = watermark;
        }
        return turns;
    }

    /** Empty if the last move was the seat's own. */
    private OptionalLong turnOf(PlayerId seat, List<Journal.Entry> entries) {
        long first = 0;
        for (Journal.Entry entry : entries.reversed()) {
            PlayerId actor = CommandActor.actorOf(entry.command());
            if (actor.equals(seat)) {
                return first == 0 ? OptionalLong.empty() : OptionalLong.of(first);
            }
            // In Trump Card a seat also moves for a player who has none.
            if (seats.contains(actor)) {
                first = entry.firstSeq();
            }
        }
        return OptionalLong.of(first);
    }
}
