/**
 * Minimal seat-token issuance and resolution: binds a connection to exactly one
 * {@code PlayerId}, authorizing command submission (no impersonation) and selecting the
 * redaction viewpoint for reads and the event stream (architecture.md §6).
 */
package scboardgame.server.auth;
