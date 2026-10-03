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
        //
        // 65 -> 74 picked up by moving `.engine-ref` from 1af0191 to 5124302, one bump per engine
        // commit: 66 BW10.10 Hasten The End (`LeadershipCardEffect.DrawsEventCards`), 67 BW10.13
        // Khala Devotee (`MayRotateOrderStackAtPlanningPhaseEnd`), 68 BW10.11 Make Do With Little,
        // 69 BW10.12 Tactical Mastery (`PlacesConquestPointTokensAtResolution`), 70/71/72 the Zerg/
        // Terran/Protoss Stage III Leadership cards (new `LeadershipCardEffect` variants and real
        // `effects` content), 73 the Brood War Event cards (`EventCardDef.availability` and
        // `Catalog.broodWarEventDeckRemovalCounts`, rulesEngine #37), 74 the Encrypted Data Chip/
        // Xel'Naga Artifact effects (rulesEngine #43), and 75 (moving on to 401b8b1) the Desperate
        // Measures effect (rulesEngine #38). All additive; the server
        // still serves the exporter's own bytes (see `isExactlyTheEngineExporterOutput`).
        //
        // 75 -> 79 picked up by moving `.engine-ref` from 401b8b1 to 6e614ce, one bump per engine
        // PR: 76 Subtle Planning (#39, `EventCardEffect.DefersOwnLeadershipChoiceUntilOthersReveal`),
        // 77 Heroic Strategy (#41, `EventCardEffect.GrantsBattleAbilities` and the `GainCondition`
        // branches `OwnFrontLineIsAnyHero`/`ExceedsOpposingHealthBy`/`AnyOf`), 78 Fortified
        // Position (#40, `ExecutesDefendOrder`) and 79 Inspiring Leadership (#42,
        // `ExecutesUnusedStageIILeadershipCard`). All additive.
        assertEquals(79, root.get("schemaVersion").intValue(), "engine catalog schema version is 79");
        assertEquals(79, CatalogJson.SCHEMA_VERSION);
    }

    @Test
    void isExactlyTheEngineExporterOutput() {
        assertEquals(CatalogExporter.toJson(catalog), CatalogJson.toJson(catalog),
                "the catalog must be served via CatalogExporter, never re-implemented");
    }
}
