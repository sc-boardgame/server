/**
 * The observe channel's transport: SSE (primary) / WebSocket (optional) streaming of redacted
 * events per subscriber, plus resumption-cursor logic keyed on the global event {@code seq}
 * (architecture.md §5).
 */
package scboardgame.server.stream;
