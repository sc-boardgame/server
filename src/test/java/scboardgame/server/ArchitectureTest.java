package scboardgame.server;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * The facade-ban (architecture.md §3, §10 / plan.md §4): the server's main sources may depend on
 * the engine only through its public facade and public sealed value types, never an internal.
 *
 * <p>This is framed as an <b>allow-list</b>, not a deny-list, of engine packages, so a brand-new
 * engine internal package (a future {@code engine.something} added at some later milestone) is
 * banned by construction the moment it's introduced — nobody has to remember to add it to a
 * deny-list.
 *
 * <p>Verified against the engine sources (rulesEngine, as of this writing): the engine's packages
 * under {@code engine..} are {@code catalog}, {@code command}, {@code effect}, {@code event},
 * {@code query}, {@code reduce} (incl. {@code reduce.decider}, {@code reduce.applier}),
 * {@code rng}, {@code rules}, {@code state}, {@code view}, plus the top-level {@code engine}
 * package itself holding {@code Engine}, {@code EngineImpl}, {@code ReduceResult}, and
 * {@code LegalCommandGenerator}. Only the packages listed in {@link #ALLOWED_PACKAGES} below are
 * reachable from the server; everything else — most importantly {@code engine.reduce..} and
 * {@code engine.effect..} — is off limits.
 */
class ArchitectureTest {

    private static final String[] ALLOWED_PACKAGES = {
        // The server's own code.
        "scboardgame.server..",
        // The JDK.
        "java..",
        "javax..",
        // The engine's public facade + public sealed value types (architecture.md §1, §3).
        "engine",           // Engine, EngineImpl, ReduceResult, LegalCommandGenerator
        "engine.command",   // Command, Rejection
        "engine.event",     // Event
        "engine.view",      // PlayerView, RedactedEvent, EventRedactor, RedactedOrder
        "engine.state",     // GameState and the public state value types (incl. Rng)
        "engine.catalog",   // Catalog, CatalogExporter, CatalogFixtures
        "engine.rng",       // Prng (the seeded-generator stepping algorithm)
        "engine.rules",     // RuleId
        "engine.query",     // id/enum query types the codec needs (e.g. GridCoordinate)
        // Libraries the server depends on (build.gradle.kts).
        "com.fasterxml.jackson..",
        "io.javalin..",
        "org.eclipse.jetty..",
        // Not a server-chosen library dependency in its own right — the engine's public facade
        // (GameState.newGame, Ruleset) exposes org.pcollections types directly (PVector/PSet), so
        // this is a legitimate transitive part of the engine's public API surface, same as
        // engine.state itself. Internals under engine.reduce../engine.effect.. stay banned.
        "org.pcollections..",
        // Persistence (persistence/plan.md §1 task 1/3): javax.sql.DataSource isn't under
        // java.. (that only covers java.sql, already reachable), and the three JDBC-adjacent
        // libraries persistence/ depends on need their own allow-list entries so the facade-ban
        // rule above doesn't also reject scboardgame.server.persistence itself — the confinement
        // rule below is what actually keeps these four out of every *other* package.
        "javax.sql..",
        "org.postgresql..",
        "com.zaxxer.hikari..",
        "org.flywaydb..",
        // Not itself JDBC — SqlErrors' retry-at-WARN logging (task 7) — but needed here for the
        // same reason: without it, the facade-ban rule above would reject persistence/ itself.
        "org.slf4j..",
    };

    /**
     * The JDBC-adjacent packages every class outside {@code scboardgame.server.persistence} is
     * banned from touching (persistence/plan.md §6 decision 6). Kept as one shared constant so the
     * confinement rule below and {@link #theJdbcConfinementRuleBitesWhenAnOutsideClassImportsSql()}
     * (which proves it bites) can't drift apart.
     */
    private static final String[] JDBC_PACKAGES = {
        "java.sql..", "javax.sql..", "org.postgresql..", "com.zaxxer.hikari..", "org.flywaydb..",
    };

    @Test
    void serverMainSourcesOnlyDependOnTheEngineFacadeAndAllowedLibraries() {
        JavaClasses importedClasses = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("scboardgame.server", "engine");

        ArchRule rule = classes()
            .that().resideInAPackage("scboardgame.server..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(ALLOWED_PACKAGES)
            .because(
                "the server may touch the engine only through its public facade and public "
                    + "sealed value types (architecture.md §1, §3) — never engine.reduce.. , "
                    + "engine.effect.. , or any other engine internal"
            );

        rule.check(importedClasses);
    }

    /**
     * The JDBC-confinement rule (persistence/plan.md §6 decision 6, P1 task 3): every class outside
     * {@code scboardgame.server.persistence} is banned from depending on JDBC/Hikari/Flyway/the
     * Postgres driver — no handler, host, or codec class ever touches a {@code Connection}. This is
     * a second, independent rule from the facade ban above (which governs the engine boundary);
     * this one governs the JDBC boundary, and is deliberately a deny-list (of the concrete
     * libraries {@code build.gradle.kts} pulls in for persistence) rather than an allow-list,
     * because there is nothing to allow-list here — every server package other than {@code
     * persistence} itself must simply never see these.
     */
    @Test
    void jdbcIsConfinedToThePersistencePackage() {
        JavaClasses importedClasses = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("scboardgame.server");

        jdbcConfinementRule().check(importedClasses);
    }

    private static ArchRule jdbcConfinementRule() {
        return noClasses().that().resideOutsideOfPackage("scboardgame.server.persistence..")
            .should().dependOnClassesThat().resideInAnyPackage(JDBC_PACKAGES)
            .because("all JDBC use is confined to scboardgame.server.persistence "
                + "(persistence/plan.md §6 decision 6) — no handler, host, or codec class "
                + "ever touches a Connection");
    }

    /**
     * Proves the confinement rule actually bites (the discipline {@code
     * CodecContractTest.theAlarmBitesWhenAVariantIsDropped} already follows for the codec drift
     * alarm): imports a small synthetic class — {@link BadFixture}, living in this test package,
     * outside {@code scboardgame.server.persistence}, exactly the position a real violation would
     * occupy — that declares a {@code java.sql.Connection} field, and confirms the rule reports it.
     *
     * <p>This automated proof is the permanent regression guard; it was <em>additionally</em>
     * verified once by hand against a real source file (temporarily adding {@code import
     * java.sql.Connection;} to {@code host/GameHostRegistry.java}, confirming the real {@code
     * ./gradlew test} run failed, then reverting) — see the P1 "As implemented" note for the exact
     * failure message that run produced.
     */
    @Test
    void theJdbcConfinementRuleBitesWhenAnOutsideClassImportsSql() {
        JavaClasses fixtureClasses = new ClassFileImporter()
            .importClasses(BadFixture.class, java.sql.Connection.class);

        AssertionError violation = org.junit.jupiter.api.Assertions.assertThrows(
                AssertionError.class, () -> jdbcConfinementRule().check(fixtureClasses));
        org.junit.jupiter.api.Assertions.assertTrue(
                violation.getMessage().contains("BadFixture"),
                "the failure must name the offending class: " + violation.getMessage());
    }

    /**
     * A synthetic stand-in for "some class outside {@code persistence} that shouldn't touch
     * JDBC" — see {@link #theJdbcConfinementRuleBitesWhenAnOutsideClassImportsSql()}.
     */
    private static final class BadFixture {
        @SuppressWarnings("unused")
        java.sql.Connection connection;
    }
}
