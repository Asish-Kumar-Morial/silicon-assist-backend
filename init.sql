-- ═══════════════════════════════════════════════════════════════════════════
--  init-db.sql — run once by docker-entrypoint-initdb.d on first container start
--
--  1. Enable pgvector extension
--  2. Create the vector_store table (Spring AI schema)
--  3. Create all production indexes needed by DocumentManagementService
-- ═══════════════════════════════════════════════════════════════════════════

-- Extension ─────────────────────────────────────────────────────────────────
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pg_trgm;   -- required for GIN trigram index

-- vector_store table (Spring AI PgVectorStore schema) ──────────────────────
-- Spring AI creates this automatically on startup if it doesn't exist,
-- but we create it here explicitly so indexes can reference it.
CREATE TABLE IF NOT EXISTS vector_store (
    id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    content  TEXT,
    metadata JSONB,
    embedding vector(1024)   -- must match spring.ai.vectorstore.pgvector.dimensions
);

-- ── Indexes ──────────────────────────────────────────────────────────────────

-- 2. Trigram index on content — enables fast ILIKE keyword search
--    Used by DocumentManagementService Tier 1/2/3 queries.
CREATE INDEX IF NOT EXISTS idx_vs_content_trgm
    ON vector_store
    USING GIN (content gin_trgm_ops);

-- 3. Section prefix search — branch-scoped keyword tiers
--    section ILIKE 'B.Tech(CSE)%' hits this index directly.
CREATE INDEX IF NOT EXISTS idx_vs_section
    ON vector_store ((metadata->>'section'));

-- 4. File-level operations (list, delete, chunk count per file)
CREATE INDEX IF NOT EXISTS idx_vs_file_name
    ON vector_store ((metadata->>'file_name'));

-- 5. Partial index — table-chunk-only scans (MMR boost path)
CREATE INDEX IF NOT EXISTS idx_vs_table_chunks
    ON vector_store ((metadata->>'is_table'))
    WHERE metadata->>'is_table' = 'true';

-- 6. Composite index for ORDER BY clause in keyword queries
--    ORDER BY (is_table = 'true') DESC, page_number::int ASC
CREATE INDEX IF NOT EXISTS idx_vs_is_table_page
    ON vector_store (
        (metadata->>'is_table'),
        ((metadata->>'page_number')::int)
    );

-- Verify ─────────────────────────────────────────────────────────────────────
DO $$
BEGIN
    RAISE NOTICE 'init-db.sql: pgvector + pg_trgm extensions enabled, vector_store table and all indexes created.';
END $$;