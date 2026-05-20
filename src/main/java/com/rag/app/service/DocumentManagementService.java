package com.rag.app.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Document catalogue and branch-aware keyword search service.
 *
 * ┌─────────────────────────────────────────────────────────────────────────┐
 * │  REQUIRED POSTGRESQL INDEXES (run once; safe on a live database)       │
 * │                                                                         │
 * │  CREATE EXTENSION IF NOT EXISTS pg_trgm;                               │
 * │  CREATE INDEX IF NOT EXISTS idx_vs_content_trgm                        │
 * │      ON vector_store USING GIN (content gin_trgm_ops);                 │
 * │  CREATE INDEX IF NOT EXISTS idx_vs_section                             │
 * │      ON vector_store ((metadata->>'section'));                          │
 * │  CREATE INDEX IF NOT EXISTS idx_vs_file_name                           │
 * │      ON vector_store ((metadata->>'file_name'));                        │
 * │  CREATE INDEX IF NOT EXISTS idx_vs_table_chunks                        │
 * │      ON vector_store ((metadata->>'is_table'))                         │
 * │      WHERE metadata->>'is_table' = 'true';                             │
 * │  CREATE INDEX IF NOT EXISTS idx_vs_is_table_page                       │
 * │      ON vector_store (                                                  │
 * │          (metadata->>'is_table'),                                       │
 * │          ((metadata->>'page_number')::int)                              │
 * │      );                                                                 │
 * └─────────────────────────────────────────────────────────────────────────┘
 *
 * KEYWORD SEARCH STRATEGY — five tiers:
 *
 *  Tier 1  — Exact section prefix + all tokens AND
 *  Tier 2  — Exact section prefix + any token OR
 *  Tier 2b — PG shared section fetch (MCA/iMCA/M.Tech/M.Sc/Ph.D intake)
 *  Tier 2c — Shared-topic section fetch (fee, scholarship, hostel, etc.)
 *             This is the key new tier: topics that are typically stored in
 *             sections with no branch prefix are fetched directly, then the
 *             LLM extracts the right row using the [BRANCH] hint in context.
 *  Tier 3  — Global AND → Global OR fallback
 *
 *  All tiers exclude TOC chunks via SQL WHERE clause.
 *  Branch isolation: exact canonical prefix matching prevents cross-program hits.
 *  Ranking: table chunks first, then ascending page order.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentManagementService {

    private final JdbcTemplate jdbcTemplate;

    private static final double KEYWORD_DISTANCE_SENTINEL = -1.0;
    private static final int    SCOPED_LIMIT              = 10;
    private static final int    GLOBAL_LIMIT              = 12;
    private static final int    SECTION_DIRECT_LIMIT      = 6;
    private static final int    MIN_CONTENT_LENGTH        = 40;

    /** SQL fragment that excludes TOC chunks and near-empty stubs. */
    private static final String EXCLUDE_TOC_SQL =
            "  AND content NOT ILIKE '%CONTENT DETAILS%'\n" +
                    "  AND content NOT ILIKE '%PAGE #%'\n" +
                    "  AND LENGTH(TRIM(content)) >= " + MIN_CONTENT_LENGTH + "\n";

    // ── PG intake config (unchanged) ──────────────────────────────────────────

    private static final Set<String> PG_BRANCHES = Set.of(
            "MCA", "iMCA", "M.Tech", "M.Sc", "Ph.D");

    private static final List<String> PG_INTAKE_SECTIONS = List.of(
            "PG Intake", "Program Intake", "Postgraduate Admissions",
            "MCA Intake", "iMCA Intake", "M.Tech Intake", "M.Sc Intake");

    private static final Set<String> PG_INTAKE_TOPICS = Set.of(
            "intake", "seat", "seats", "admission", "capacity");

    // ── Shared-topic section config (NEW) ─────────────────────────────────────

    /**
     * Topics that are commonly stored in sections with no branch prefix.
     * When branch-scoped search (Tier 1/2) returns nothing, Tier 2c fetches
     * these sections directly and lets the LLM extract the correct row using
     * the [BRANCH] tag injected into the context header.
     *
     * Map key   = topic string (matches RagQueryService.detectTopic() output)
     * Map value = ordered list of section labels to try (first non-empty wins)
     */
    private static final Map<String, List<String>> SHARED_TOPIC_SECTIONS = new LinkedHashMap<>();
    static {
        SHARED_TOPIC_SECTIONS.put("fee", List.of(
                "Fee Structure", "Program Fees", "Fees", "Tuition Fee",
                "Fee Details", "UG Fee Structure", "B.Tech Fee Structure"));
        SHARED_TOPIC_SECTIONS.put("scholarship", List.of(
                "Scholarship", "Scholarships", "Scholarship Details",
                "Financial Aid", "Merit Scholarship"));
        SHARED_TOPIC_SECTIONS.put("hostel", List.of(
                "Hostel", "Hostel Fees", "Hostel Facility",
                "Accommodation", "Hostel Details"));
        SHARED_TOPIC_SECTIONS.put("transport", List.of(
                "Transport", "Transport Fees", "Bus Facility",
                "Transportation", "Transport Details"));
        SHARED_TOPIC_SECTIONS.put("intake", List.of(
                "Program Intake", "Intake", "Seats", "Total Seats",
                "UG Intake", "Admission Intake", "Program Seats"));
        SHARED_TOPIC_SECTIONS.put("contact", List.of(
                "Contact", "Contact Details", "Contact Us",
                "Important Contacts", "Helpdesk"));
        SHARED_TOPIC_SECTIONS.put("loan", List.of(
                "Education Loan", "Loan", "Bank Loan",
                "Financial Assistance"));
        SHARED_TOPIC_SECTIONS.put("refund", List.of(
                "Refund", "Refund Policy", "Cancellation",
                "Fee Refund"));
        SHARED_TOPIC_SECTIONS.put("document", List.of(
                "List of Documents Required", "Documents Required", "Documents",
                "Required Documents"));
        SHARED_TOPIC_SECTIONS.put("placement", List.of(
                "Placement", "Placements", "Placement Details",
                "Campus Placement", "Career Services"));
        SHARED_TOPIC_SECTIONS.put("selection", List.of(
                "Selection", "Selection Process", "Admission Process",
                "Merit List", "Selection Criteria"));
        SHARED_TOPIC_SECTIONS.put("reservation", List.of(
                "Reservation", "Reservation Policy", "Category Reservation",
                "Reserved Seats"));
        SHARED_TOPIC_SECTIONS.put("calendar", List.of(
                "Admission Calendar", "Admission Calender", "Important Dates",
                "Schedule"));
        SHARED_TOPIC_SECTIONS.put("withdrawal", List.of(
                "Withdraw from Program after Enrollment", "Withdrawal",
                "Cancellation"));
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  DOCUMENT CATALOGUE
    // ══════════════════════════════════════════════════════════════════════════

    public List<String> listDocuments() {
        try {
            return jdbcTemplate.queryForList(
                    """
                    SELECT DISTINCT metadata->>'file_name' AS file_name
                    FROM   vector_store
                    WHERE  metadata->>'file_name' IS NOT NULL
                    ORDER  BY 1
                    """,
                    String.class);
        } catch (Exception e) {
            log.error("listDocuments failed", e);
            return List.of();
        }
    }

    public int deleteDocument(String fileName) {
        if (fileName == null || fileName.isBlank()) return 0;
        try {
            int deleted = jdbcTemplate.update(
                    "DELETE FROM vector_store WHERE metadata->>'file_name' = ?",
                    fileName);
            log.info("Deleted {} chunks for '{}'", deleted, fileName);
            return deleted;
        } catch (Exception e) {
            log.error("deleteDocument failed for '{}'", fileName, e);
            return 0;
        }
    }

    public long totalChunks() {
        try {
            Long n = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM vector_store", Long.class);
            return n != null ? n : 0L;
        } catch (Exception e) {
            log.error("totalChunks failed", e);
            return 0L;
        }
    }

    public long chunksForFile(String fileName) {
        if (fileName == null || fileName.isBlank()) return 0L;
        try {
            Long n = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM vector_store WHERE metadata->>'file_name' = ?",
                    Long.class, fileName);
            return n != null ? n : 0L;
        } catch (Exception e) {
            log.error("chunksForFile failed for '{}'", fileName, e);
            return 0L;
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  KEYWORD SEARCH — PUBLIC API
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Five-tier branch-aware keyword search.
     *
     * @param keyPhrase       short phrase like "B.Tech fee" or "MCA intake"
     * @param canonicalBranch canonical branch name, or {@code null} if no branch detected
     * @param topic           detected topic (fee/scholarship/hostel/…), or empty string
     */
    public List<Document> keywordSearch(String keyPhrase, String canonicalBranch, String topic) {
        if (keyPhrase == null || keyPhrase.isBlank()) return List.of();

        List<String> tokens = tokenise(keyPhrase);
        if (tokens.isEmpty()) return List.of();

        String  phraseLower   = keyPhrase.toLowerCase();
        boolean isPgBranch    = canonicalBranch != null && PG_BRANCHES.contains(canonicalBranch);
        boolean isIntakeTopic = PG_INTAKE_TOPICS.stream().anyMatch(phraseLower::contains);
        boolean isSharedTopic = topic != null && SHARED_TOPIC_SECTIONS.containsKey(topic);

        // ── Tier 1: exact section prefix + all tokens AND ──────────────────────
        if (canonicalBranch != null && !canonicalBranch.isBlank()) {
            List<Document> andHits = searchByExactSection(canonicalBranch, tokens, false);
            if (!andHits.isEmpty()) {
                log.debug("Tier 1 (branch AND): {} hits — branch='{}' tokens={}",
                        andHits.size(), canonicalBranch, tokens);
                // Augment with PG intake if relevant
                if (isPgBranch && isIntakeTopic) {
                    List<Document> pgIntake = fetchPgIntakeSection(canonicalBranch);
                    if (!pgIntake.isEmpty()) {
                        log.debug("Tier 2b (PG intake augment): {} extra hits", pgIntake.size());
                        return deduplicateList(pgIntake, andHits);
                    }
                }
                return andHits;
            }

            // ── Tier 2: exact section prefix + any token OR ────────────────────
            List<Document> orHits = searchByExactSection(canonicalBranch, tokens, true);
            if (!orHits.isEmpty()) {
                log.debug("Tier 2 (branch OR): {} hits — branch='{}' tokens={}",
                        orHits.size(), canonicalBranch, tokens);
                if (isPgBranch && isIntakeTopic) {
                    List<Document> pgIntake = fetchPgIntakeSection(canonicalBranch);
                    if (!pgIntake.isEmpty()) {
                        log.debug("Tier 2b (PG intake augment): {} extra hits", pgIntake.size());
                        return deduplicateList(pgIntake, orHits);
                    }
                }
                return orHits;
            }

            // ── Tier 2b: PG shared intake direct fetch ─────────────────────────
            if (isPgBranch && isIntakeTopic) {
                List<Document> pgIntake = fetchPgIntakeSection(canonicalBranch);
                if (!pgIntake.isEmpty()) {
                    log.debug("Tier 2b (PG intake direct): {} hits — branch='{}'",
                            pgIntake.size(), canonicalBranch);
                    return pgIntake;
                }
            }

            // ── Tier 2c: shared-topic section direct fetch ─────────────────────
            // Triggered when branch-scoped search found nothing but the topic is
            // known to live in a shared (no-branch-prefix) section.
            // Examples: "B.Tech fee" → no section starts with "B.Tech" in Fee Structure
            //           "B.Tech scholarship" → Scholarship section not branch-prefixed
            if (isSharedTopic) {
                List<Document> sharedHits = fetchSharedTopicSection(topic, canonicalBranch);
                if (!sharedHits.isEmpty()) {
                    log.debug("Tier 2c (shared topic): {} hits — topic='{}' branch='{}'",
                            sharedHits.size(), topic, canonicalBranch);
                    return sharedHits;
                }
            }

            log.debug("All branch-scoped tiers: 0 hits for '{}' — falling to Tier 3",
                    canonicalBranch);
        } else {
            // No branch detected — still try shared-topic fetch if applicable
            if (isSharedTopic) {
                List<Document> sharedHits = fetchSharedTopicSection(topic, null);
                if (!sharedHits.isEmpty()) {
                    log.debug("Tier 2c (shared topic, no branch): {} hits — topic='{}'",
                            sharedHits.size(), topic);
                    return sharedHits;
                }
            }
        }

        // ── Tier 3: global scan ────────────────────────────────────────────────
        List<Document> general = searchAllChunks(tokens);
        log.debug("Tier 3 (global): {} hits — tokens={}", general.size(), tokens);
        return general;
    }

    /** Backward-compatible overload — topic defaults to empty (no Tier 2c). */
    public List<Document> keywordSearch(String keyPhrase, String canonicalBranch) {
        return keywordSearch(keyPhrase, canonicalBranch, "");
    }

    /** Backward-compatible overload — no branch or topic context. */
    public List<Document> keywordSearch(String keyPhrase) {
        return keywordSearch(keyPhrase, null, "");
    }

    /**
     * Fetches all chunks whose section exactly matches the given label.
     * TOC chunks and stubs are excluded.
     */
    public List<Document> findBySection(String sectionLabel) {
        if (sectionLabel == null || sectionLabel.isBlank()) return List.of();
        try {
            String sql = """
                    SELECT content,
                           metadata->>'file_name'   AS file_name,
                           metadata->>'page_number' AS page_number,
                           metadata->>'chunk_index' AS chunk_index,
                           metadata->>'is_table'    AS is_table,
                           metadata->>'section'     AS section
                    FROM   vector_store
                    WHERE  LOWER(metadata->>'section') = LOWER(?)
                    """ + EXCLUDE_TOC_SQL + """
                    ORDER  BY (metadata->>'is_table' = 'true') DESC,
                              (metadata->>'page_number')::int  ASC
                    LIMIT  ?
                    """;
            return jdbcTemplate.query(
                    sql,
                    (rs, n) -> buildDocument(rs),
                    sectionLabel, SECTION_DIRECT_LIMIT);
        } catch (Exception e) {
            log.error("findBySection failed for '{}'", sectionLabel, e);
            return List.of();
        }
    }

    public List<Document> findMcaCurriculumStructure(String semesterLabel) {
        if (semesterLabel == null || semesterLabel.isBlank()) return List.of();
        try {
            String sql = """
                    SELECT content,
                           metadata->>'file_name'   AS file_name,
                           metadata->>'page_number' AS page_number,
                           metadata->>'chunk_index' AS chunk_index,
                           metadata->>'is_table'    AS is_table,
                           metadata->>'section'     AS section
                    FROM   vector_store
                    WHERE  metadata->>'file_name' ILIKE '%MCA%'
                      AND  content ILIKE ?
                      AND  content ILIKE '%THEORY%'
                      AND  content ILIKE '%PRACTICAL%'
                    ORDER  BY (metadata->>'is_table' = 'true') DESC,
                              (metadata->>'page_number')::int ASC
                    LIMIT  10
                    """;
            return jdbcTemplate.query(sql, (rs, n) -> buildDocument(rs), "%" + semesterLabel + "%");
        } catch (Exception e) {
            log.error("findMcaCurriculumStructure failed — semester='{}'", semesterLabel, e);
            return List.of();
        }
    }

    public List<Document> findMcaElectives() {
        try {
            String sql = """
                    SELECT content,
                           metadata->>'file_name'   AS file_name,
                           metadata->>'page_number' AS page_number,
                           metadata->>'chunk_index' AS chunk_index,
                           metadata->>'is_table'    AS is_table,
                           metadata->>'section'     AS section
                    FROM   vector_store
                    WHERE  metadata->>'file_name' ILIKE '%MCA%'
                      AND  (content ILIKE '%List of Electives%'
                            OR content ILIKE '%Program Elective%')
                    ORDER  BY (metadata->>'is_table' = 'true') DESC,
                              (metadata->>'page_number')::int ASC
                    LIMIT  10
                    """;
            return jdbcTemplate.query(sql, (rs, n) -> buildDocument(rs));
        } catch (Exception e) {
            log.error("findMcaElectives failed", e);
            return List.of();
        }
    }

    public List<Document> findMcaCourseChunks(String subjectHint, String courseCode, boolean lab) {
        String key = courseCode != null && !courseCode.isBlank() ? courseCode : subjectHint;
        if (key == null || key.isBlank()) return List.of();
        try {
            String sql = """
                    SELECT content,
                           metadata->>'file_name'   AS file_name,
                           metadata->>'page_number' AS page_number,
                           metadata->>'chunk_index' AS chunk_index,
                           metadata->>'is_table'    AS is_table,
                           metadata->>'section'     AS section
                    FROM   vector_store
                    WHERE  metadata->>'file_name' ILIKE '%MCA%'
                      AND  content ILIKE ?
                    ORDER  BY
                              CASE
                                WHEN content ILIKE '%Evaluation Scheme%' THEN 0
                                WHEN content ILIKE '%Detailed Syllabus%' THEN 1
                                ELSE 2
                              END,
                              (metadata->>'is_table' = 'true') DESC,
                              (metadata->>'page_number')::int ASC,
                              (metadata->>'chunk_index')::int ASC
                    LIMIT  12
                    """;
            String pattern = "%" + key + "%";
            List<Document> docs = jdbcTemplate.query(sql, (rs, n) -> buildDocument(rs), pattern);
            if (!lab) {
                return docs.stream()
                        .filter(d -> {
                            String all = ((d.getText() != null ? d.getText() : "") + " "
                                    + String.valueOf(d.getMetadata().get("section"))).toLowerCase();
                            return !all.contains(" lab") && !all.contains("laboratory")
                                    && !all.contains("viva-voce") && !all.contains("lab record");
                        })
                        .toList();
            }
            return docs;
        } catch (Exception e) {
            log.error("findMcaCourseChunks failed — key='{}' lab={}", key, lab, e);
            return List.of();
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  TIER 2C — SHARED-TOPIC SECTION FETCH  (NEW)
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Fetches chunks for topics that live in shared (no-branch-prefix) sections.
     *
     * Strategy:
     *  1. Try each known section label for this topic in order — first non-empty wins.
     *  2. Content-based fallback: search for topic keywords in content, optionally
     *     filtered by branch name so we don't return completely irrelevant chunks.
     *
     * The returned chunks are raw (contain data for ALL programs). The LLM uses
     * the [BRANCH] tag injected into the context header to extract the right row.
     *
     * @param topic           one of the keys in SHARED_TOPIC_SECTIONS
     * @param canonicalBranch branch name for content fallback, or null
     */
    private List<Document> fetchSharedTopicSection(String topic, String canonicalBranch) {
        List<String> sectionLabels = SHARED_TOPIC_SECTIONS.getOrDefault(topic, List.of());

        // Step 1: try section labels in order
        for (String label : sectionLabels) {
            List<Document> hits = findBySection(label);
            if (!hits.isEmpty()) {
                log.debug("Shared topic '{}': found {} hits via section='{}'",
                        topic, hits.size(), label);
                return hits;
            }
        }

        // Step 2: section ILIKE fallback (section name contains topic keyword)
        List<Document> ilikeHits = findBySectionIlike(topic);
        if (!ilikeHits.isEmpty()) {
            log.debug("Shared topic '{}': found {} hits via section ILIKE", topic, ilikeHits.size());
            return ilikeHits;
        }

        // Step 3: content-based fallback
        List<Document> contentHits = searchContentForTopic(topic, canonicalBranch);
        if (!contentHits.isEmpty()) {
            log.debug("Shared topic '{}': found {} hits via content fallback", topic, contentHits.size());
        }
        return contentHits;
    }

    /**
     * Finds chunks whose section label contains the topic keyword (case-insensitive).
     */
    private List<Document> findBySectionIlike(String topic) {
        if (topic == null || topic.isBlank()) return List.of();
        try {
            String sql = """
                    SELECT content,
                           metadata->>'file_name'   AS file_name,
                           metadata->>'page_number' AS page_number,
                           metadata->>'chunk_index' AS chunk_index,
                           metadata->>'is_table'    AS is_table,
                           metadata->>'section'     AS section
                    FROM   vector_store
                    WHERE  metadata->>'section' ILIKE ?
                    """ + EXCLUDE_TOC_SQL + """
                    ORDER  BY (metadata->>'is_table' = 'true') DESC,
                              (metadata->>'page_number')::int  ASC
                    LIMIT  ?
                    """;
            return jdbcTemplate.query(
                    sql,
                    (rs, n) -> buildDocument(rs),
                    "%" + escapeIlike(topic) + "%", SECTION_DIRECT_LIMIT);
        } catch (Exception e) {
            log.error("findBySectionIlike failed for topic='{}'", topic, e);
            return List.of();
        }
    }

    /**
     * Content-based fallback for shared topics.
     *
     * For fee queries: searches for "per semester" or "fee structure" or "tuition".
     * For other topics: searches for the topic keyword directly.
     * Optionally filters by branch name in content.
     */
    private List<Document> searchContentForTopic(String topic, String canonicalBranch) {
        // Build topic-specific content conditions
        String topicCondition = buildTopicContentCondition(topic);
        if (topicCondition.isBlank()) return List.of();

        try {
            List<Object> params = new ArrayList<>();
            String branchFilter = "";
            if (canonicalBranch != null && !canonicalBranch.isBlank()) {
                branchFilter = "  AND content ILIKE ?\n";
                params.add("%" + escapeIlike(canonicalBranch) + "%");
            }

            String sql = """
                    SELECT content,
                           metadata->>'file_name'   AS file_name,
                           metadata->>'page_number' AS page_number,
                           metadata->>'chunk_index' AS chunk_index,
                           metadata->>'is_table'    AS is_table,
                           metadata->>'section'     AS section
                    FROM   vector_store
                    WHERE  (%s)
                    """.formatted(topicCondition)
                    + branchFilter
                    + EXCLUDE_TOC_SQL
                    + """
                    ORDER  BY (metadata->>'is_table' = 'true') DESC,
                              (metadata->>'page_number')::int  ASC
                    LIMIT  %d
                    """.formatted(SECTION_DIRECT_LIMIT);

            return jdbcTemplate.query(sql, (rs, n) -> buildDocument(rs), params.toArray());
        } catch (Exception e) {
            log.error("searchContentForTopic failed — topic='{}' branch='{}'",
                    topic, canonicalBranch, e);
            return List.of();
        }
    }

    /**
     * Builds SQL content conditions specific to each topic.
     * Returns a WHERE sub-expression (no leading AND).
     */
    private String buildTopicContentCondition(String topic) {
        return switch (topic) {
            case "fee" ->
                    "content ILIKE '%per semester%'" +
                            " OR content ILIKE '%fee structure%'" +
                            " OR content ILIKE '%tuition%'" +
                            " OR content ILIKE '%admission fee%'" +
                            " OR content ILIKE '%one-time fee%'";
            case "scholarship" ->
                    "content ILIKE '%scholarship%'" +
                            " OR content ILIKE '%merit%'" +
                            " OR content ILIKE '%financial aid%'";
            case "hostel" ->
                    "content ILIKE '%hostel%'" +
                            " OR content ILIKE '%accommodation%'" +
                            " OR content ILIKE '%room rent%'";
            case "transport" ->
                    "content ILIKE '%transport%'" +
                            " OR content ILIKE '%bus%'" +
                            " OR content ILIKE '%commute%'";
            case "intake" ->
                    "content ILIKE '%intake%'" +
                            " OR content ILIKE '%seats%'" +
                            " OR content ILIKE '%total seats%'";
            case "placement" ->
                    "content ILIKE '%placement%'" +
                            " OR content ILIKE '%campus recruitment%'" +
                            " OR content ILIKE '%hired%'";
            case "selection" ->
                    "content ILIKE '%selection%'" +
                            " OR content ILIKE '%merit list%'" +
                            " OR content ILIKE '%cutoff%'";
            case "loan" ->
                    "content ILIKE '%education loan%'" +
                            " OR content ILIKE '%bank loan%'";
            case "refund" ->
                    "content ILIKE '%refund%'" +
                            " OR content ILIKE '%cancellation%'";
            case "document" ->
                    "content ILIKE '%documents required%'" +
                            " OR content ILIKE '%name of the document%'" +
                            " OR content ILIKE '%allotment letter%'" +
                            " OR content ILIKE '%migration certificate%'" +
                            " OR content ILIKE '%reservation certificate%'";
            case "calendar" ->
                    "content ILIKE '%admission calendar%'" +
                            " OR content ILIKE '%admission calender%'" +
                            " OR content ILIKE '%important dates%'" +
                            " OR content ILIKE '%schedule%'";
            case "withdrawal" ->
                    "content ILIKE '%withdraw from program%'" +
                            " OR content ILIKE '%leave the institution%'" +
                            " OR content ILIKE '%cancellation%'";
            case "contact" ->
                    "content ILIKE '%contact%'" +
                            " OR content ILIKE '%helpdesk%'" +
                            " OR content ILIKE '%phone%'" +
                            " OR content ILIKE '%email%'";
            default ->
                    "content ILIKE '%" + escapeIlike(topic) + "%'";
        };
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  PG INTAKE DIRECT FETCH  (unchanged)
    // ══════════════════════════════════════════════════════════════════════════

    private List<Document> fetchPgIntakeSection(String canonicalBranch) {
        String branchIntakeLabel = canonicalBranch + " Intake";
        List<Document> hits = findBySection(branchIntakeLabel);
        if (!hits.isEmpty()) {
            log.debug("PG intake: found {} hits via section='{}'", hits.size(), branchIntakeLabel);
            return hits;
        }
        for (String label : PG_INTAKE_SECTIONS) {
            hits = findBySection(label);
            if (!hits.isEmpty()) {
                log.debug("PG intake: found {} hits via shared section='{}'", hits.size(), label);
                return hits;
            }
        }
        hits = searchContentForBranchIntake(canonicalBranch);
        if (!hits.isEmpty()) {
            log.debug("PG intake: found {} hits via content fallback for '{}'",
                    hits.size(), canonicalBranch);
        }
        return hits;
    }

    private List<Document> searchContentForBranchIntake(String canonicalBranch) {
        String branchToken = escapeIlike(canonicalBranch);
        try {
            String sql = """
                    SELECT content,
                           metadata->>'file_name'   AS file_name,
                           metadata->>'page_number' AS page_number,
                           metadata->>'chunk_index' AS chunk_index,
                           metadata->>'is_table'    AS is_table,
                           metadata->>'section'     AS section
                    FROM   vector_store
                    WHERE  content ILIKE ?
                      AND  (content ILIKE '%intake%'
                         OR content ILIKE '%seat%'
                         OR content ILIKE '%admission%')
                    """ + EXCLUDE_TOC_SQL + """
                    ORDER  BY (metadata->>'is_table' = 'true') DESC,
                              (metadata->>'page_number')::int  ASC
                    LIMIT  ?
                    """;
            return jdbcTemplate.query(
                    sql,
                    (rs, n) -> buildDocument(rs),
                    "%" + branchToken + "%", SECTION_DIRECT_LIMIT);
        } catch (Exception e) {
            log.error("searchContentForBranchIntake failed for '{}'", canonicalBranch, e);
            return List.of();
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  PRIVATE SEARCH IMPLEMENTATIONS
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Searches chunks whose section starts with the EXACT canonical branch prefix.
     * Uses PostgreSQL regex (~*) for word-boundary matching.
     */
    private List<Document> searchByExactSection(String canonicalBranch,
                                                List<String> tokens,
                                                boolean useOr) {
        String sectionRegex  = buildSectionRegex(canonicalBranch);
        String logic         = useOr ? " OR " : " AND ";
        String tokenConditions = tokens.stream()
                .map(t -> "content ILIKE ?")
                .collect(Collectors.joining(logic));

        List<Object> params = new ArrayList<>();
        params.add(sectionRegex);
        tokens.forEach(t -> params.add("%" + t + "%"));

        String sql = """
                SELECT content,
                       metadata->>'file_name'   AS file_name,
                       metadata->>'page_number' AS page_number,
                       metadata->>'chunk_index' AS chunk_index,
                       metadata->>'is_table'    AS is_table,
                       metadata->>'section'     AS section
                FROM   vector_store
                WHERE  metadata->>'section' ~* ?
                  AND  (%s)
                """.formatted(tokenConditions)
                + EXCLUDE_TOC_SQL
                + """
                ORDER  BY (metadata->>'is_table' = 'true') DESC,
                          (metadata->>'page_number')::int  ASC
                LIMIT  %d
                """.formatted(SCOPED_LIMIT);

        try {
            return jdbcTemplate.query(sql, (rs, n) -> buildDocument(rs), params.toArray());
        } catch (Exception e) {
            log.error("Section keyword search failed — branch='{}' useOr={}", canonicalBranch, useOr, e);
            return List.of();
        }
    }

    /**
     * Builds a PostgreSQL case-insensitive regex (~*) for exact branch prefix matching.
     *
     * Examples:
     *   "MCA"            → "^MCA([^a-zA-Z0-9]|$)"
     *   "iMCA"           → "^iMCA([^a-zA-Z0-9]|$)"
     *   "B.Tech"         → "^B\.Tech([^a-zA-Z0-9(L]|$)"
     *   "B.Tech(CSE)"    → "^B\.Tech\(CSE\)([^a-zA-Z0-9]|$)"
     *   "B.Tech Lateral" → "^B\.Tech Lateral([^a-zA-Z0-9]|$)"
     */
    private String buildSectionRegex(String canonicalBranch) {
        String escaped = canonicalBranch
                .replace(".", "\\.")
                .replace("(", "\\(")
                .replace(")", "\\)");
        if (canonicalBranch.equals("B.Tech")) {
            return "^B\\.Tech([^a-zA-Z0-9(L]|$)";
        }
        return "^" + escaped + "([^a-zA-Z0-9]|$)";
    }

    /** Global AND search, falling back to OR when AND returns nothing. */
    private List<Document> searchAllChunks(List<String> tokens) {
        List<Document> hits = searchAllChunksWithLogic(tokens, false);
        if (hits.isEmpty() && tokens.size() > 1) {
            hits = searchAllChunksWithLogic(tokens, true);
            log.debug("Global AND→OR fallback: {} hits", hits.size());
        }
        return hits;
    }

    private List<Document> searchAllChunksWithLogic(List<String> tokens, boolean useOr) {
        String logic          = useOr ? " OR " : " AND ";
        String tokenConditions = tokens.stream()
                .map(t -> "content ILIKE ?")
                .collect(Collectors.joining(logic));

        List<Object> params = new ArrayList<>();
        tokens.forEach(t -> params.add("%" + t + "%"));

        String sql = """
                SELECT content,
                       metadata->>'file_name'   AS file_name,
                       metadata->>'page_number' AS page_number,
                       metadata->>'chunk_index' AS chunk_index,
                       metadata->>'is_table'    AS is_table,
                       metadata->>'section'     AS section
                FROM   vector_store
                WHERE  %s
                """.formatted(tokenConditions)
                + EXCLUDE_TOC_SQL
                + """
                ORDER  BY (metadata->>'is_table' = 'true') DESC,
                          (metadata->>'page_number')::int  ASC
                LIMIT  %d
                """.formatted(GLOBAL_LIMIT);

        try {
            return jdbcTemplate.query(sql, (rs, n) -> buildDocument(rs), params.toArray());
        } catch (Exception e) {
            log.error("Global keyword search failed — tokens={} useOr={}", tokens, useOr, e);
            return List.of();
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  DEDUPLICATION
    // ══════════════════════════════════════════════════════════════════════════

    private List<Document> deduplicateList(List<Document> primary, List<Document> secondary) {
        Map<String, Document> seen = new LinkedHashMap<>();
        for (Document d : primary)   seen.putIfAbsent(fingerprint(d.getText()), d);
        for (Document d : secondary) seen.putIfAbsent(fingerprint(d.getText()), d);
        return new ArrayList<>(seen.values());
    }

    private String fingerprint(String text) {
        return text == null ? "" : text.toLowerCase().replaceAll("\\s+", " ").trim();
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  TOKENISATION
    // ══════════════════════════════════════════════════════════════════════════

    private List<String> tokenise(String keyPhrase) {
        return Arrays.stream(keyPhrase.trim().split("\\s+"))
                .map(this::escapeIlike)
                .filter(t -> t.length() > 1)
                .collect(Collectors.toList());
    }

    private String escapeIlike(String token) {
        return token.replace("\\", "\\\\")
                .replace("%",  "\\%")
                .replace("_",  "\\_");
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  ROW MAPPER
    // ══════════════════════════════════════════════════════════════════════════

    private Document buildDocument(ResultSet rs) throws SQLException {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("file_name",   nvl(rs.getString("file_name"),   "unknown"));
        meta.put("page_number", parseIntOrZero(rs.getString("page_number")));
        meta.put("chunk_index", parseIntOrZero(rs.getString("chunk_index")));
        meta.put("is_table",    nvl(rs.getString("is_table"),    "false"));
        meta.put("section",     nvl(rs.getString("section"),     ""));
        meta.put("distance",    KEYWORD_DISTANCE_SENTINEL);
        return new Document(rs.getString("content"), meta);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  HELPERS
    // ══════════════════════════════════════════════════════════════════════════

    private String nvl(String value, String fallback) {
        return (value != null && !value.isBlank()) ? value : fallback;
    }

    private int parseIntOrZero(String s) {
        try { return s != null ? Integer.parseInt(s.trim()) : 0; }
        catch (NumberFormatException e) { return 0; }
    }
}
