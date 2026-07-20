/**
 * The JSON serialization boundary: {@code Command} / {@code Event}(Redacted) / {@code PlayerView}
 * / {@code Rejection} / {@code Catalog} to and from JSON. Reflection-driven outbound serialization
 * and a strict inbound command registry, guarded by a sealed-subtype drift-alarm contract test
 * (architecture.md §4).
 *
 * <h2>Layout</h2>
 * <ul>
 *   <li>{@link scboardgame.server.codec.OutboundJson} — the generic reflection-driven encoder
 *       (engine → JSON) plus the versioned envelopes; covers every {@code RedactedEvent} /
 *       {@code PlayerView} / {@code Rejection} with no per-variant code.
 *   <li>{@link scboardgame.server.codec.IdCodec} — the id-encoding seam and the generic, strict
 *       JSON → value reconstructor every inbound field flows through.
 *   <li>{@link scboardgame.server.codec.CommandCodec} — the one place enumerating the command
 *       variants; strict inbound decode + symmetric outbound encode.
 *   <li>{@link scboardgame.server.codec.CatalogJson} — a passthrough to {@code
 *       CatalogExporter.toJson}, never a re-implementation.
 *   <li>{@link scboardgame.server.codec.DecodeError} — the typed well-formedness failure (S3 → 400).
 * </ul>
 *
 * <h2>Conventions decided once, applied everywhere (architecture.md §4.4)</h2>
 * <ul>
 *   <li><b>Discriminator split.</b> Inbound commands use {@code "@type"} as their top-level variant
 *       selector; every other sealed union — outbound events/rejections/state unions, and inbound
 *       <em>nested</em> unions like {@code Upgrade} and {@code ResourceCardId} — uses {@code
 *       "@kind"}. The {@code @} prefix (a deviation from architecture.md §4.4's bare {@code
 *       "type"}/{@code "kind"}) keeps the tags collision-proof against real engine components named
 *       {@code type}/{@code kind} — {@code PlaceOrder.type}, {@code GameEnded.kind}, {@code
 *       GameOverFrame.kind}.
 *   <li><b>Ids.</b> A single-component record wrapping a primitive/{@code String} that is not a
 *       sealed variant encodes as the bare scalar; composite ids encode as objects; the sealed
 *       {@code ResourceCardId} encodes as an object with a {@code "kind"}.
 *   <li><b>Maps</b> encode as a JSON array of {@code {"key":…, "value":…}} entries (composite-id
 *       keys cannot be JSON object keys).
 *   <li><b>Optional</b> encodes to its value, or JSON {@code null} when empty (never an omitted key).
 *   <li><b>Envelope version.</b> Event/view/rejection envelopes carry {@code "apiVersion"} (=
 *       {@code OutboundJson.API_VERSION}); the catalog carries the engine's own {@code
 *       "schemaVersion"}.
 * </ul>
 */
package scboardgame.server.codec;
