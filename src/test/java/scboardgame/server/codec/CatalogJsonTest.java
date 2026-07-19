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
        assertEquals(16, root.get("schemaVersion").intValue(), "engine catalog schema version is 16");
        assertEquals(16, CatalogJson.SCHEMA_VERSION);
    }

    @Test
    void isExactlyTheEngineExporterOutput() {
        assertEquals(CatalogExporter.toJson(catalog), CatalogJson.toJson(catalog),
                "the catalog must be served via CatalogExporter, never re-implemented");
    }
}
