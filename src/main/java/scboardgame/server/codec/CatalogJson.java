package scboardgame.server.codec;

import engine.catalog.Catalog;
import engine.catalog.CatalogExporter;

/**
 * The catalog → JSON boundary (architecture.md §4.1): a thin passthrough to {@code
 * CatalogExporter.toJson}. The engine already owns a stable, schema-versioned catalog dump; the
 * server must serve <em>that</em>, byte-for-byte, never re-implement the catalog shape — so this
 * class deliberately holds no serialization logic of its own, only the delegation and the
 * re-exported {@link #SCHEMA_VERSION}.
 */
public final class CatalogJson {

    /** The catalog dump's schema version, owned by the engine ({@code CatalogExporter.CATALOG_SCHEMA_VERSION}). */
    public static final int SCHEMA_VERSION = CatalogExporter.CATALOG_SCHEMA_VERSION;

    private CatalogJson() {
    }

    /** The engine's own catalog JSON for {@code catalog}, unchanged (already carries {@code "schemaVersion"}). */
    public static String toJson(Catalog catalog) {
        return CatalogExporter.toJson(catalog);
    }
}
