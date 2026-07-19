package scboardgame.server;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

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
}
