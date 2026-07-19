/**
 * How the initial {@code GameState} is obtained: from scratch via {@code GameState.newGame}
 * (the real path), from a loaded snapshot/journal, or (test scope only) a fixture. The one
 * genuinely engine-version-sensitive piece, intentionally isolated (architecture.md §9).
 */
package scboardgame.server.bootstrap;
