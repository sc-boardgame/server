package scboardgame.server.host;

import engine.state.GameState;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * A serialized {@code GameState} paired with the journal {@code seq} it was taken at — S6's
 * "snapshot" (architecture.md §7, plan Hurdle 9): a pure fold-<em>shortcut</em> cache, never the
 * source of truth. {@link DurableJournal#load} may use one to skip re-deriving the command journal
 * from scratch up to {@code watermark}, but the journal is what it re-folds to catch up past it —
 * a snapshot on its own is never enough to reconstruct {@code current} (see {@code
 * DurableJournal}'s own note on why, and {@code DurableJournalTest}'s "journal wins over a stale
 * snapshot" proof).
 *
 * <p>{@code GameState}'s own {@code serialVersionUID}/RNG-outcome staleness risk (this record's
 * whole reason for existing as a distinct, clearly-labeled type rather than just serializing
 * {@code GameState} directly wherever convenient) is exactly why the seed record ({@link
 * Journal.Seed}) — not a snapshot — is what a durable journal is anchored to.
 */
public record GameSnapshot(long watermark, GameState state) implements Serializable {

    /**
     * Writes {@code snapshot} to {@code file}, fsync'd before returning (a crash immediately after
     * this call still leaves a fully-written, readable snapshot — never a torn one) — though, being
     * a pure cache, losing it entirely costs nothing but a slower next reload (a full journal fold).
     */
    public static void writeTo(Path file, GameSnapshot snapshot) {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (FileOutputStream fileOut = new FileOutputStream(file.toFile())) {
                try (ObjectOutputStream out = new ObjectOutputStream(fileOut)) {
                    out.writeObject(snapshot);
                    out.flush();
                    fileOut.getFD().sync();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to write snapshot to " + file, e);
        }
    }

    /** Empty if {@code file} doesn't exist — a missing snapshot is never an error, just a cache miss. */
    public static Optional<GameSnapshot> readIfPresent(Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try (FileInputStream fileIn = new FileInputStream(file.toFile());
                ObjectInputStream in = new ObjectInputStream(fileIn)) {
            return Optional.of((GameSnapshot) in.readObject());
        } catch (IOException | ClassNotFoundException | ClassCastException e) {
            // A snapshot is a pure cache: a corrupt/unreadable/stale-class file is a cache miss,
            // never a hard failure — the journal alone can always rebuild `current` from scratch.
            return Optional.empty();
        }
    }
}
