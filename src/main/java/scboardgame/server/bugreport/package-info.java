/**
 * The bug-report endpoint: a player's freetext plus the server's own journal and state, filed as a
 * GitHub issue. Off unless {@code SC_BUGREPORT_GITHUB_REPO} and {@code SC_BUGREPORT_GITHUB_TOKEN}
 * are both set — see {@link scboardgame.server.bugreport.BugReportConfig}.
 */
package scboardgame.server.bugreport;
