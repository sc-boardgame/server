/**
 * The <b>only</b> package in the server permitted to touch JDBC (persistence/plan.md §6 decision
 * 6), enforced by {@code ArchitectureTest.jdbcIsConfinedToThePersistencePackage}: no handler, host,
 * or codec class anywhere else in {@code scboardgame.server} may depend on {@code java.sql..},
 * {@code javax.sql..}, {@code org.postgresql..}, {@code com.zaxxer.hikari..}, or {@code
 * org.flywaydb..}. Every other package reaches durable storage only through {@link
 * scboardgame.server.host.Journal} (unchanged — {@code PostgresJournal} lands in P2 as one more
 * implementation behind it) or the small configuration/version types defined here.
 *
 * <h2>What lives here (P1)</h2>
 * <ul>
 *   <li>{@link scboardgame.server.persistence.PersistenceConfig} — reads {@code SCBG_*} environment
 *       variables into a typed record; {@code MEMORY} is the default so the existing suite and the
 *       local dev loop stay database-free (plan.md §6 decision 5).</li>
 *   <li>{@link scboardgame.server.persistence.Database} — owns the Hikari pool and the Flyway
 *       migrate-or-validate decision; the only place a {@code DataSource} is constructed.</li>
 *   <li>{@link scboardgame.server.persistence.SqlErrors} — classifies which {@code SQLException}s
 *       are safe to retry and drives the retry loop P2's idempotent {@code append} relies on.</li>
 *   <li>{@link scboardgame.server.persistence.BuildInfo} — the build-injected {@code
 *       engine.version}/{@code server.version} stamps for the {@code game} row (task 8).</li>
 * </ul>
 *
 * <p>P1 ships no runtime behavior change: nothing outside test code constructs a {@code Database}
 * yet. {@code PostgresJournal}, {@code JournalFencedException}, and {@code GameRegistry} — the
 * classes that actually read and write {@code game}/{@code game_entry}/{@code game_event} — are
 * P2's job.
 */
package scboardgame.server.persistence;
