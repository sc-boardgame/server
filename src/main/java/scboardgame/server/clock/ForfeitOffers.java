package scboardgame.server.clock;

import engine.state.PlayerId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * AIs that want to give up, and what their opponents say to it. An AI may go once more than half of
 * them agree. It plays on as soon as that can't happen any more, which includes a tie, and when the
 * round ends without an answer. It asks at most once a round. Not thread-safe: {@link GameClocks} guards it.
 */
final class ForfeitOffers {

    private static final class Offer {
        private final List<PlayerId> voters;
        private final Map<PlayerId, Boolean> answers = new LinkedHashMap<>();

        private Offer(List<PlayerId> voters) {
            this.voters = new ArrayList<>(voters);
        }

        private boolean accepted() {
            return count(true) * 2 > voters.size();
        }

        private boolean refused() {
            return count(false) * 2 >= voters.size();
        }

        private long count(boolean answer) {
            return answers.values().stream().filter(given -> given == answer).count();
        }
    }

    private final Map<PlayerId, Offer> open = new LinkedHashMap<>();
    private final Map<PlayerId, Integer> lastAsked = new HashMap<>();
    private int round;

    /** @return false if nobody can answer, or the seat has asked in this round already */
    boolean ask(PlayerId ai, List<PlayerId> voters, int inRound) {
        if (voters.isEmpty() || lastAsked.getOrDefault(ai, -1) == inRound) {
            return false;
        }
        lastAsked.put(ai, inRound);
        round = inRound;
        open.put(ai, new Offer(voters));
        return true;
    }

    /** @return false if {@code ai} doesn't ask this voter */
    boolean answer(PlayerId voter, PlayerId ai, boolean accept) {
        Offer offer = open.get(ai);
        if (offer == null || !offer.voters.contains(voter)) {
            return false;
        }
        offer.answers.put(voter, accept);
        return true;
    }

    /**
     * Drops what no longer counts: voters and AIs that left the game or changed hands, and offers of an earlier round.
     *
     * @return whether anything changed
     */
    boolean tidy(int inRound, Predicate<PlayerId> mayAsk, Predicate<PlayerId> mayAnswer) {
        boolean changed = open.keySet().removeIf(ai -> inRound != round || !mayAsk.test(ai));
        for (Offer offer : open.values()) {
            changed |= offer.voters.removeIf(voter -> !mayAnswer.test(voter));
            offer.answers.keySet().retainAll(offer.voters);
        }
        return changed;
    }

    /** Closes what is decided and returns the AIs that may give up. */
    List<PlayerId> settle() {
        List<PlayerId> leaving = open.entrySet().stream().filter(entry -> entry.getValue().accepted()).map(Map.Entry::getKey).toList();
        open.values().removeIf(offer -> offer.accepted() || offer.refused());
        return leaving;
    }

    List<ClockSnapshot.ForfeitOffer> snapshot() {
        return open.entrySet().stream().map(entry -> new ClockSnapshot.ForfeitOffer(entry.getKey(),
                List.copyOf(entry.getValue().voters), List.copyOf(entry.getValue().answers.keySet()))).toList();
    }
}
