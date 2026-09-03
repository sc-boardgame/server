package scboardgame.server.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.fasterxml.jackson.databind.JsonNode;
import engine.catalog.Catalog;
import engine.catalog.CatalogExporter;
import engine.catalog.CatalogFixtures;
import org.junit.jupiter.api.Test;

/**
 * The catalog boundary (phase doc Task 3): {@link CatalogJson} is a passthrough to {@code
 * CatalogExporter.toJson} — its output parses and carries the engine's own {@code schemaVersion},
 * and it is byte-for-byte the exporter's, never a re-implementation.
 */
class CatalogJsonTest {

    private final Catalog catalog = CatalogFixtures.m1Stub();

    @Test
    void outputParsesAndCarriesSchemaVersion() {
        String json = CatalogJson.toJson(catalog);
        JsonNode root = assertDoesNotThrow(() -> OutboundJson.mapper().readTree(json));
        assertEquals(CatalogExporter.CATALOG_SCHEMA_VERSION, root.get("schemaVersion").intValue());
        // 36 -> 65 picked up by moving `.engine-ref` to 0e05081 (the Brood War arc, engine
        // BW1-BW10). The catalog record itself was reshaped, not just extended: the seven
        // per-faction scalars (`normalOrderTokenCounts`, `specialOrderTokenCounts`,
        // `combatCardHandLimit`, `startingUnits`, `startingWorkers`, `startingTransports`,
        // `moduleSpaceLimit`) moved into `factionSheets`/`broodWarFactionSheets` as
        // `FactionSheetDef`s; `PlanetDef`'s `areaCount`/`conquestPointValues`/`unitLimitPerArea`
        // collapsed into `areas: AreaDef[]`; `BuildingDef.unlocksUnit` became `unlocksUnits`;
        // every def gained `availability: ComponentAvailability`; and `installations`,
        // `leadershipCards`, `broodWarUnitOverlays` and `guardTokenComponentLimit` are new. The
        // literal is asserted alongside the engine constant on purpose: without it, a schema bump
        // would silently satisfy the first assertion and this test would stop being a drift alarm.
        assertEquals(65, root.get("schemaVersion").intValue(), "engine catalog schema version is 65");
        assertEquals(65, CatalogJson.SCHEMA_VERSION);
    }

    @Test
    void isExactlyTheEngineExporterOutput() {
        assertEquals(CatalogExporter.toJson(catalog), CatalogJson.toJson(catalog),
                "the catalog must be served via CatalogExporter, never re-implemented");
    }
}
