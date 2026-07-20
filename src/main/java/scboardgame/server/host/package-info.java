/**
 * {@code GameHost}: the single stateful object. Owns the current {@code GameState}, the
 * single-writer command pipeline (one total order into {@code Engine.reduce}), the append-only
 * command journal, and the subscriber registry for the observe channel (architecture.md §2, §3).
 */
package scboardgame.server.host;
