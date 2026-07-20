package scboardgame.server;

import engine.EngineImpl;
import engine.catalog.CatalogFixtures;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Proves the engine resolves on the classpath via the composite build (settings.gradle.kts) and
 * that the fabricated {@code sc-boardgame:engine} coordinate substitution actually wires up to
 * real engine classes (architecture.md §3, plan.md S0 exit checklist).
 *
 * <p>{@code CatalogFixtures.m1Stub()} is public main-source in {@code engine.catalog} — despite
 * the "stub" name it holds the real base-game catalog as of engine M6.10 — so it is a legitimate
 * {@code Catalog} to construct an {@code EngineImpl} with here.
 */
class EngineLinkageSmokeTest {

    @Test
    void engineImplConstructsFromTheRealCatalog() {
        EngineImpl engine = new EngineImpl(CatalogFixtures.m1Stub());

        assertNotNull(engine);
    }
}
