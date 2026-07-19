/**
 * The JSON serialization boundary: {@code Command} / {@code Event}(Redacted) / {@code PlayerView}
 * / {@code Rejection} / {@code Catalog} to and from JSON. Reflection-driven outbound serialization
 * and a strict inbound command registry, guarded by a sealed-subtype drift-alarm contract test
 * (architecture.md §4).
 */
package scboardgame.server.codec;
