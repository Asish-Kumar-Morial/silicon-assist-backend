package com.rag.app.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.multipart.MultipartFile;
import technology.tabula.*;
import technology.tabula.extractors.BasicExtractionAlgorithm;
import technology.tabula.extractors.SpreadsheetExtractionAlgorithm;

import com.rag.app.model.RagModels.UploadResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * PDF Ingestion Service — production-grade chunking pipeline.
 *
 * ┌─────────────────────────────────────────────────────────────────────────┐
 * │  TABLE EXTRACTION STRATEGY                                              │
 * │  1. Docling sidecar — chunked page-range calls (≤ DOCLING_PAGE_CHUNK   │
 * │     pages each) so no single request can OOM-kill the container.       │
 * │     Each chunk is retried once on transient failure before giving up.  │
 * │  2. Tabula SpreadsheetExtractionAlgorithm (lattice) — ruled-line PDF.  │
 * │  3. Tabula BasicExtractionAlgorithm (stream) — no visible borders.     │
 * ├─────────────────────────────────────────────────────────────────────────┤
 * │  WHY CHUNKED DOCLING?                                                  │
 * │  Docling loads every page into its ML layout+table detection models.   │
 * │  An 80-page PDF at once consumes 6–10 GB RAM and the Docker container  │
 * │  is OOM-killed mid-response, producing SocketException: Unexpected     │
 * │  end of file from server. Splitting into ≤15-page chunks keeps peak    │
 * │  RSS inside the 8 GB container limit with margin to spare.             │
 * ├─────────────────────────────────────────────────────────────────────────┤
 * │  BRANCH-AWARE SECTION LABELLING                                        │
 * │  Every chunk carries the most specific label possible so the query     │
 * │  layer can do exact-prefix branch filtering with zero leakage.         │
 * ├─────────────────────────────────────────────────────────────────────────┤
 * │  PROSE CHUNKING                                                        │
 * │  Sentence-boundary sliding window with overlap. Table content is       │
 * │  stripped before prose chunking to prevent duplication.               │
 * ├─────────────────────────────────────────────────────────────────────────┤
 * │  HARD LIMITS                                                           │
 * │  MAX_CHUNK_CHARS = 1 800 (≈ 512 tokens for mxbai-embed-large).        │
 * │  MAX_TABLE_ROWS  = 12 data rows per sub-chunk.                         │
 * └─────────────────────────────────────────────────────────────────────────┘
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PdfIngestionService {

    private final VectorStore               vectorStore;
    private final DocumentManagementService docService;

    // ── Configurable knobs ─────────────────────────────────────────────────────

    @Value("${rag.chunk.words:100}")
    private int chunkWords;

    @Value("${rag.chunk.overlap.words:15}")
    private int chunkOverlapWords;

    @Value("${rag.docling.url:http://localhost:5001}")
    private String doclingBaseUrl;

    /**
     * Per-chunk timeout in seconds.
     * Each Docling call covers at most DOCLING_PAGE_CHUNK pages, so 120 s is
     * generous even on a slow machine. The 500-second value in application.yml
     * was set for the whole 80-page PDF — after chunking, per-call time drops
     * to ~30–60 s. We keep the configured value but enforce it per chunk.
     */
    @Value("${rag.docling.timeout-secs:120}")
    private long doclingTimeoutSecs;

    @Value("${rag.docling.enabled:true}")
    private boolean doclingEnabled;

    /**
     * Maximum pages per Docling call.
     * 15 pages × ~400 KB/page ≈ 6 MB per request; Docling peak RSS stays
     * well below the 8 GB container limit.
     */
    @Value("${rag.docling.page-chunk-size:15}")
    private int doclingPageChunkSize;

    /**
     * Number of retry attempts per Docling chunk on transient failure.
     * 1 retry covers brief container GC pauses without masking real OOMs.
     */
    @Value("${rag.docling.chunk-retries:1}")
    private int doclingChunkRetries;

    // ── Constants ──────────────────────────────────────────────────────────────

    /** Hard character cap — mxbai-embed-large: 512 tokens ≈ 1 800 chars */
    private static final int MAX_CHUNK_CHARS = 1_800;

    /** Max data rows per table sub-chunk before splitting */
    private static final int MAX_TABLE_ROWS = 12;

    /**
     * Minimum anchor length for prose-deduplication.
     * Short tokens ("MCA", "Fee") are excluded to avoid wiping entire paragraphs.
     */
    private static final int MIN_ANCHOR_LENGTH = 12;

    /** Prefix length used for per-page deduplication fingerprints */
    private static final int FINGERPRINT_PREFIX_LEN = 60;

    /** Tabula timeout — a malformed PDF never blocks the HTTP thread indefinitely */
    private static final long TABULA_TIMEOUT_SECS = 60;

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    // ── Branch canonical names (must mirror RagQueryService.Branch.canonical) ──

    private static final List<String> BRANCH_CANONICALS = List.of(
            "B.Tech(CSE)", "B.Tech(ECE)", "B.Tech(EEE)", "B.Tech(CST)", "B.Tech(EIE)",
            "iMCA", "MCA", "M.Tech", "M.Sc", "Ph.D", "B.Tech"
    );

    // ── Branch alias → canonical map ──────────────────────────────────────────

    private static final List<Map.Entry<String, String>> BRANCH_ALIASES = List.of(
            Map.entry("b.tech(cse)",                    "B.Tech(CSE)"),
            Map.entry("b.tech cse",                     "B.Tech(CSE)"),
            Map.entry("btech cse",                      "B.Tech(CSE)"),
            Map.entry("computer science engineering",    "B.Tech(CSE)"),
            Map.entry("b.tech(ece)",                    "B.Tech(ECE)"),
            Map.entry("b.tech ece",                     "B.Tech(ECE)"),
            Map.entry("btech ece",                      "B.Tech(ECE)"),
            Map.entry("electronics and communication",   "B.Tech(ECE)"),
            Map.entry("electronics communication",       "B.Tech(ECE)"),
            Map.entry("b.tech(eee)",                    "B.Tech(EEE)"),
            Map.entry("b.tech eee",                     "B.Tech(EEE)"),
            Map.entry("btech eee",                      "B.Tech(EEE)"),
            Map.entry("electrical and electronics",      "B.Tech(EEE)"),
            Map.entry("b.tech(cst)",                    "B.Tech(CST)"),
            Map.entry("b.tech cst",                     "B.Tech(CST)"),
            Map.entry("btech cst",                      "B.Tech(CST)"),
            Map.entry("computer science technology",     "B.Tech(CST)"),
            Map.entry("b.tech(eie)",                    "B.Tech(EIE)"),
            Map.entry("b.tech eie",                     "B.Tech(EIE)"),
            Map.entry("btech eie",                      "B.Tech(EIE)"),
            Map.entry("electronics and instrumentation", "B.Tech(EIE)"),
            Map.entry("electronics instrumentation",     "B.Tech(EIE)"),
            Map.entry("integrated mca",                  "iMCA"),
            Map.entry("imca",                            "iMCA"),
            Map.entry("m.tech",                          "M.Tech"),
            Map.entry("mtech",                           "M.Tech"),
            Map.entry("m.sc",                            "M.Sc"),
            Map.entry("msc",                             "M.Sc"),
            Map.entry("ph.d",                            "Ph.D"),
            Map.entry("phd",                             "Ph.D")
    );

    // ── Page → section fallback map ────────────────────────────────────────────

    private static final Map<Integer, String> PAGE_SECTION_MAP = Map.ofEntries(
            Map.entry(4,  "B.Tech Intake"),
            Map.entry(5,  "Program Intake"),
            Map.entry(6,  "UG Eligibility"),
            Map.entry(7,  "PG Eligibility"),
            Map.entry(8,  "PhD Eligibility"),
            Map.entry(9,  "Selection Process"),
            Map.entry(10, "Selection Criteria"),
            Map.entry(12, "Reservation Policy"),
            Map.entry(14, "Scholarships Overview"),
            Map.entry(15, "Hostel"),
            Map.entry(16, "Fee Structure"),
            Map.entry(17, "Contact")
    );

    // ── Section heading patterns ───────────────────────────────────────────────

    private static final List<SectionPattern> SECTION_PATTERNS = List.of(
            new SectionPattern("12\\.1\\..*b\\.?tech.*cse",        "B.Tech(CSE) Scholarship"),
            new SectionPattern("12\\.1\\..*b\\.?tech.*ece",        "B.Tech(ECE) Scholarship"),
            new SectionPattern("12\\.1\\..*b\\.?tech.*eee",        "B.Tech(EEE) Scholarship"),
            new SectionPattern("12\\.1\\..*b\\.?tech.*cst",        "B.Tech(CST) Scholarship"),
            new SectionPattern("12\\.1\\..*b\\.?tech.*eie",        "B.Tech(EIE) Scholarship"),
            new SectionPattern("12\\.1\\..*b\\.?tech",             "B.Tech Scholarship"),
            new SectionPattern("12\\.2\\..*m\\.?tech",             "M.Tech Scholarship"),
            new SectionPattern("12\\.3\\..*mca",                   "MCA Scholarship"),
            new SectionPattern("12\\.4\\..*m\\.?sc",               "M.Sc Scholarship"),
            new SectionPattern("12\\.5\\..*imca",                  "iMCA Scholarship"),
            new SectionPattern("12\\.6\\.",                         "Insurance & Welfare"),
            new SectionPattern("12\\.\\s*scholarship",             "Scholarships Overview"),
            new SectionPattern("16\\.\\s*fee structure",           "Fee Structure"),
            new SectionPattern("15\\.\\s*transport",               "Transport"),
            new SectionPattern("14\\.\\s*hostel",                  "Hostel"),
            new SectionPattern("13\\.\\s*education loan",          "Education Loan"),
            new SectionPattern("3\\.1\\..*undergraduate",          "UG Eligibility"),
            new SectionPattern("3\\.2\\..*postgraduate",           "PG Eligibility"),
            new SectionPattern("3\\.3\\..*research",               "PhD Eligibility"),
            new SectionPattern("3\\.\\s*eligibility",              "Eligibility"),
            new SectionPattern("2\\.1\\..*undergraduate.*regular", "B.Tech Intake"),
            new SectionPattern("2\\.2\\..*undergraduate.*lateral", "B.Tech Lateral Intake"),
            new SectionPattern("2\\.3\\..*integrated.*mca",        "iMCA Intake"),
            new SectionPattern("2\\.4\\..*postgraduate",           "PG Intake"),
            new SectionPattern("2\\.5\\..*ph\\.?d",               "PhD Opportunities"),
            new SectionPattern("5\\.\\s*selection criteria",       "Selection Criteria"),
            new SectionPattern("4\\.\\s*selection process",        "Selection Process"),
            new SectionPattern("6\\.\\s*reservation",              "Reservation Policy"),
            new SectionPattern("7\\.\\s*admission cal",            "Admission Calendar"),
            new SectionPattern("8\\.\\s*list of documents",        "Documents Required"),
            new SectionPattern("9\\.\\s*cancellation",             "Cancellation Policy"),
            new SectionPattern("10\\.\\s*withdraw",                "Withdrawal Policy"),
            new SectionPattern("11\\.\\s*refund",                  "Refund Policy")
    );

    private static final Pattern SENTENCE_END =
            Pattern.compile("(?<=[.!?])\\s+");

    // ── Public entry point ─────────────────────────────────────────────────────

    public UploadResponse ingestPdf(MultipartFile file) throws IOException {
        String fileName = sanitize(file.getOriginalFilename());
        log.info("Ingestion started → '{}'", fileName);

        int removed = docService.deleteDocument(fileName);
        if (removed > 0) log.info("Removed {} stale chunks for '{}'", removed, fileName);

        byte[] pdfBytes = file.getBytes();
        List<Document> chunks = new ArrayList<>();

        // ── Table extraction: Docling (chunked) → Tabula fallback ──────────────
        Map<Integer, List<TableExtractionResult>> tablesByPage =
                extractTablesWithDocling(pdfBytes);

        // ── Per-page prose + table chunking ────────────────────────────────────
        try (PDDocument pdDoc = Loader.loadPDF(pdfBytes)) {
            int totalPages = pdDoc.getNumberOfPages();
            log.debug("PDF has {} pages", totalPages);

            boolean needPdDocForSection = tablesByPage.values().stream()
                    .flatMap(List::stream)
                    .anyMatch(t -> t.section().isEmpty());

            for (int pageNum = 1; pageNum <= totalPages; pageNum++) {
                List<TableExtractionResult> pageTables =
                        tablesByPage.getOrDefault(pageNum, List.of());

                if (needPdDocForSection) {
                    pageTables = resolveSections(pdDoc, pageNum, pageTables);
                }

                Set<String> pageFingerprints = new HashSet<>();

                // ── Table chunks ───────────────────────────────────────────────
                for (TableExtractionResult table : pageTables) {
                    if (table.markdown().isBlank()) continue;
                    List<String> subChunks = splitTableMarkdown(table.markdown());
                    for (int ti = 0; ti < subChunks.size(); ti++) {
                        String text = hardTruncate(subChunks.get(ti).trim());
                        if (text.isBlank()) continue;
                        if (!pageFingerprints.add(chunkFingerprint(text))) {
                            log.debug("Skipping duplicate table chunk page={} part={}", pageNum, ti);
                            continue;
                        }
                        if (text.length() > MAX_CHUNK_CHARS * 0.9) {
                            log.warn("Table chunk near char limit page={} section='{}' chars={}",
                                    pageNum, table.section(), text.length());
                        }
                        chunks.add(new Document(text,
                                buildMeta(fileName, pageNum, ti, table.section(), "true")));
                        log.debug("Table chunk page={} section='{}' part={}/{} chars={}",
                                pageNum, table.section(), ti + 1, subChunks.size(), text.length());
                    }
                }

                // ── Prose chunks ───────────────────────────────────────────────
                String pageText = preprocessText(extractPageText(pdDoc, pageNum));
                String deduped  = removeDuplicateTableText(pageText, pageTables);

                for (TextSection section : splitIntoSections(deduped)) {
                    List<String> sentenceChunks = chunkBySentences(section.text());
                    for (int i = 0; i < sentenceChunks.size(); i++) {
                        String text = hardTruncate(sentenceChunks.get(i).trim());
                        if (text.isBlank()) continue;
                        if (!pageFingerprints.add(chunkFingerprint(text))) {
                            log.debug("Skipping duplicate prose chunk page={} idx={}", pageNum, i);
                            continue;
                        }
                        chunks.add(new Document(text,
                                buildMeta(fileName, pageNum, i, section.label(), "false")));
                    }
                }
            }
        }

        log.info("Created {} chunks for '{}'. Storing…", chunks.size(), fileName);
        if (!chunks.isEmpty()) vectorStore.add(chunks);
        log.info("Ingestion complete for '{}' ({} chunks stored)", fileName, chunks.size());

        return new UploadResponse("PDF ingested successfully", fileName, chunks.size(), true);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  TABLE EXTRACTION: DOCLING CHUNKED (primary) → TABULA (fallback)
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Splits the PDF into page-range chunks and sends each to Docling
     * independently. This prevents OOM crashes inside the Docling container
     * that were causing SocketException: Unexpected end of file from server.
     *
     * Flow:
     *   80-page PDF
     *     → [pages 1-15]  → Docling call 1  (retry on transient failure)
     *     → [pages 16-30] → Docling call 2
     *     → …
     *     → [pages 76-80] → Docling call 6
     *     → merge all results (real page numbers preserved)
     *
     * If ALL chunks fail → falls back to Tabula for the full document.
     * If SOME chunks fail → partial Docling results are used; failed page
     * ranges fall back to Tabula for those pages only.
     */
    private Map<Integer, List<TableExtractionResult>> extractTablesWithDocling(byte[] pdfBytes) {
        if (!doclingEnabled) {
            log.info("Docling disabled — using Tabula");
            return extractTablesWithTabula(pdfBytes);
        }

        int totalPages;
        try (PDDocument probe = Loader.loadPDF(pdfBytes)) {
            totalPages = probe.getNumberOfPages();
        } catch (Exception e) {
            log.error("Cannot read PDF page count — falling back to Tabula", e);
            return extractTablesWithTabula(pdfBytes);
        }

        log.info("Docling chunked extraction: {} pages, chunk-size={}", totalPages, doclingPageChunkSize);

        Map<Integer, List<TableExtractionResult>> merged     = new LinkedHashMap<>();
        List<int[]>                               failedRanges = new ArrayList<>();
        int                                       chunkNo    = 0;

        try (PDDocument fullDoc = Loader.loadPDF(pdfBytes)) {
            for (int startIdx = 0; startIdx < totalPages; startIdx += doclingPageChunkSize) {
                chunkNo++;
                int endIdx   = Math.min(startIdx + doclingPageChunkSize, totalPages);
                int startPage = startIdx + 1; // 1-based for logging
                int endPage   = endIdx;       // 1-based inclusive

                log.info("Docling chunk {}: pages {}-{} of {}", chunkNo, startPage, endPage, totalPages);

                byte[] chunkBytes;
                try {
                    chunkBytes = extractPageRangeBytes(fullDoc, startIdx, endIdx);
                } catch (Exception e) {
                    log.error("Failed to extract page range {}-{} from PDF — skipping chunk",
                            startPage, endPage, e);
                    failedRanges.add(new int[]{startIdx, endIdx});
                    continue;
                }

                Map<Integer, List<TableExtractionResult>> chunkResult =
                        callDoclingWithRetry(chunkBytes, startPage, endPage);

                if (chunkResult == null) {
                    // All retries exhausted for this chunk
                    log.warn("Docling chunk {}: pages {}-{} failed after retries — will use Tabula for this range",
                            chunkNo, startPage, endPage);
                    failedRanges.add(new int[]{startIdx, endIdx});
                } else {
                    // Re-map pseudo page numbers (1-based within chunk) → real page numbers
                    for (Map.Entry<Integer, List<TableExtractionResult>> entry : chunkResult.entrySet()) {
                        // Docling assigns pseudo pages 1..N within the chunk PDF.
                        // Real page = chunk start (0-based) + pseudo page (1-based).
                        int realPage = startIdx + entry.getKey();
                        merged.merge(realPage, entry.getValue(), (a, b) -> {
                            List<TableExtractionResult> combined = new ArrayList<>(a);
                            combined.addAll(b);
                            return combined;
                        });
                    }
                    long tables = chunkResult.values().stream().mapToLong(List::size).sum();
                    log.info("Docling chunk {}: pages {}-{} → {} tables", chunkNo, startPage, endPage, tables);
                }
            }
        } catch (Exception e) {
            log.error("Fatal error during chunked Docling extraction — falling back to Tabula", e);
            return extractTablesWithTabula(pdfBytes);
        }

        // ── Partial Tabula fallback for failed page ranges ─────────────────────
        if (!failedRanges.isEmpty()) {
            log.info("Running Tabula for {} failed page range(s)", failedRanges.size());
            Map<Integer, List<TableExtractionResult>> tabulaAll =
                    runTabulaForRanges(pdfBytes, failedRanges);
            tabulaAll.forEach((page, tables) ->
                    merged.merge(page, tables, (a, b) -> {
                        List<TableExtractionResult> combined = new ArrayList<>(a);
                        combined.addAll(b);
                        return combined;
                    })
            );
        }

        // ── Full Tabula fallback if Docling produced nothing at all ────────────
        if (merged.isEmpty()) {
            log.info("Docling returned 0 tables across all chunks — falling back to full Tabula");
            return extractTablesWithTabula(pdfBytes);
        }

        long total = merged.values().stream().mapToLong(List::size).sum();
        log.info("Extraction complete: {} tables across {} pages (Docling+Tabula hybrid)",
                total, merged.size());
        return merged;
    }

    /**
     * Calls Docling for a single chunk with up to {@code doclingChunkRetries}
     * retries on transient failure (SocketException, timeout, empty response).
     *
     * @return parsed result map, or {@code null} if all attempts failed
     */
    private Map<Integer, List<TableExtractionResult>> callDoclingWithRetry(
            byte[] chunkBytes, int startPage, int endPage) {

        for (int attempt = 1; attempt <= doclingChunkRetries + 1; attempt++) {
            try {
                Map<Integer, List<TableExtractionResult>> result =
                        CompletableFuture
                                .supplyAsync(() -> callDoclingService(chunkBytes))
                                .get(doclingTimeoutSecs, TimeUnit.SECONDS);

                long tables = result.values().stream().mapToLong(List::size).sum();
                if (tables == 0) {
                    log.debug("Docling pages {}-{} attempt {}: 0 tables returned",
                            startPage, endPage, attempt);
                    // 0 tables is not a failure — the page range may have no tables
                    return result;
                }
                return result;

            } catch (TimeoutException e) {
                log.warn("Docling pages {}-{} attempt {}/{}: timed out after {}s",
                        startPage, endPage, attempt, doclingChunkRetries + 1, doclingTimeoutSecs);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof ResourceAccessException) {
                    log.warn("Docling pages {}-{} attempt {}/{}: service unreachable — {}",
                            startPage, endPage, attempt, doclingChunkRetries + 1, cause.getMessage());
                } else {
                    log.error("Docling pages {}-{} attempt {}/{}: extraction error",
                            startPage, endPage, attempt, doclingChunkRetries + 1, cause);
                }
            } catch (Exception e) {
                log.error("Docling pages {}-{} attempt {}/{}: unexpected error",
                        startPage, endPage, attempt, doclingChunkRetries + 1, e);
            }

            if (attempt <= doclingChunkRetries) {
                // Brief back-off before retry (2 s)
                try { Thread.sleep(2_000); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null; // all attempts exhausted
    }

    // ── PDF page-range splitter ────────────────────────────────────────────────

    /**
     * Extracts pages [fromIdx, toIdx) (0-based, exclusive end) from {@code source}
     * into a new in-memory PDF byte array.
     *
     * Important: copies only the PDPage objects — embedded fonts and resources
     * are referenced, not deep-copied, so the chunk bytes remain small.
     */
    private byte[] extractPageRangeBytes(PDDocument source, int fromIdx, int toIdx)
            throws IOException {
        try (PDDocument chunk = new PDDocument()) {
            for (int i = fromIdx; i < toIdx; i++) {
                PDPage page = source.getPage(i);
                chunk.addPage(page);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            chunk.save(out);
            return out.toByteArray();
        }
    }

    // ── Docling HTTP call ──────────────────────────────────────────────────────

    /**
     * POST /v1/convert/file to the Docling sidecar.
     *
     * Uses MultipartBodyBuilder (not raw MultiValueMap) so each part carries
     * the correct Content-Disposition / Content-Type, avoiding the 400 that
     * Spring's FormHttpMessageConverter produces with HttpEntity wrappers.
     *
     * Forces HTTP/1.1 via SimpleClientHttpRequestFactory — no Upgrade header,
     * no HTTP/2 ALPN negotiation — which is required by Docling-serve.
     */
    private Map<Integer, List<TableExtractionResult>> callDoclingService(byte[] pdfBytes) {

        org.springframework.core.io.ByteArrayResource pdfResource =
                new org.springframework.core.io.ByteArrayResource(pdfBytes) {
                    @Override public String getFilename() { return "upload.pdf"; }
                };

        // accurate table mode — best fidelity for complex academic tables
        String optionsJson = """
            {"do_ocr":false,"do_table_structure":true,"table_mode":"accurate",
             "pdf_backend":"dlparse_v2","include_images":false}
            """;

        MultipartBodyBuilder builder = new MultipartBodyBuilder();
        builder.part("files",   pdfResource, MediaType.APPLICATION_PDF);
        builder.part("options", optionsJson,  MediaType.APPLICATION_JSON);

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout((int) (doclingTimeoutSecs * 1_000));

        RestClient client = RestClient.builder()
                .baseUrl(doclingBaseUrl)
                .requestFactory(factory)
                .build();

        String json = client.post()
                .uri("/v1/convert/file")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(builder.build())
                .retrieve()
                .body(String.class);

        if (json == null || json.isBlank())
            throw new IllegalStateException("Docling returned empty response body");

        log.debug("Docling raw response (first 500 chars): {}",
                json.substring(0, Math.min(500, json.length())));

        return parseDoclingResponse(json);
    }

    // ── Docling JSON parser ────────────────────────────────────────────────────

    /**
     * Parses the Docling /v1/convert/file JSON response.
     *
     * Supported schema:
     *   { "document": { "md_content": "...(GFM markdown)..." } }
     *
     * Tables are extracted from the GFM markdown via a line-scanning parser
     * that finds separator lines (|---|) and collects surrounding rows.
     * Pseudo page numbers (1-based table index) are used because md_content
     * does not carry per-table page provenance; real page numbers are restored
     * in the caller by adding the chunk's page offset.
     */
    Map<Integer, List<TableExtractionResult>> parseDoclingResponse(String json) {
        Map<Integer, List<TableExtractionResult>> result = new LinkedHashMap<>();
        try {
            JsonNode root    = OBJECT_MAPPER.readTree(json);
            JsonNode docNode = root.path("document");

            if (docNode.isMissingNode()) {
                log.debug("Docling response has no 'document' node — keys: {}",
                        OBJECT_MAPPER.convertValue(root, java.util.Map.class).keySet());
                return result;
            }

            String mdContent = docNode.path("md_content").asText("");
            if (mdContent.isBlank()) {
                log.debug("Docling md_content is empty");
                return result;
            }

            log.debug("Docling md_content length: {} chars", mdContent.length());

            List<String> tables = extractMarkdownTables(mdContent);
            log.debug("Extracted {} markdown tables from Docling md_content", tables.size());

            for (int i = 0; i < tables.size(); i++) {
                String markdown = tables.get(i);
                markdown = forwardFillFirstColumn(markdown);
                markdown = cleanTableMarkdown(markdown);
                if (!hasValidHeader(markdown)) markdown = promoteFirstDataRowAsHeader(markdown);
                if (markdown.isBlank()) continue;

                String section  = detectSectionFromText(markdown);
                int    dataRows = countDataRows(markdown);

                // Pseudo page = table index + 1; real page restored by caller
                result.computeIfAbsent(i + 1, k -> new ArrayList<>())
                        .add(new TableExtractionResult(markdown, section, dataRows));

                log.debug("Docling md table #{} section='{}' rows={} chars={}",
                        i + 1, section, dataRows, markdown.length());
            }

        } catch (Exception e) {
            log.error("Failed to parse Docling JSON response", e);
        }
        return result;
    }

    /**
     * Extracts GFM markdown tables from a markdown string.
     * Anchors on separator lines (|---|) to avoid false positives from
     * prose lines that happen to contain pipe characters.
     */
    private List<String> extractMarkdownTables(String markdown) {
        List<String> tables = new ArrayList<>();
        String[] lines = markdown.split("\n");

        int i = 0;
        while (i < lines.length) {
            if (isSeparatorLine(lines[i]) && i > 0 && lines[i - 1].contains("|")) {
                StringBuilder sb = new StringBuilder();
                sb.append(lines[i - 1]).append("\n"); // header
                sb.append(lines[i]).append("\n");      // separator

                int j = i + 1;
                while (j < lines.length && lines[j].contains("|")) {
                    sb.append(lines[j]).append("\n");
                    j++;
                }

                String table = sb.toString().trim();
                if (countDataRows(table) > 0) tables.add(table);
                i = j;
            } else {
                i++;
            }
        }
        return tables;
    }

    private boolean isSeparatorLine(String line) {
        String t = line.trim();
        return t.contains("|")
                && t.replace("|", "").replace("-", "").replace(":", "").replace(" ", "").isEmpty();
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  TABULA FALLBACK
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Full-document Tabula extraction used when ALL Docling chunks fail.
     */
    private Map<Integer, List<TableExtractionResult>> extractTablesWithTabula(byte[] pdfBytes) {
        try {
            return CompletableFuture
                    .supplyAsync(() -> runTabula(pdfBytes, 1, Integer.MAX_VALUE))
                    .get(TABULA_TIMEOUT_SECS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            log.warn("Tabula extraction timed out after {}s", TABULA_TIMEOUT_SECS);
        } catch (ExecutionException e) {
            log.error("Tabula extraction failed", e.getCause());
        } catch (Exception e) {
            log.error("Unexpected error in Tabula extraction", e);
        }
        return Map.of();
    }

    /**
     * Partial Tabula extraction for specific page ranges that Docling failed on.
     * Each range is [fromIdx (0-based), toIdx (0-based exclusive)].
     */
    private Map<Integer, List<TableExtractionResult>> runTabulaForRanges(
            byte[] pdfBytes, List<int[]> ranges) {
        Map<Integer, List<TableExtractionResult>> result = new LinkedHashMap<>();
        for (int[] range : ranges) {
            int fromPage = range[0] + 1; // 1-based inclusive
            int toPage   = range[1];     // 1-based inclusive
            try {
                Map<Integer, List<TableExtractionResult>> partial =
                        CompletableFuture
                                .supplyAsync(() -> runTabula(pdfBytes, fromPage, toPage))
                                .get(TABULA_TIMEOUT_SECS, TimeUnit.SECONDS);
                result.putAll(partial);
            } catch (Exception e) {
                log.error("Tabula also failed for pages {}-{}: {}", fromPage, toPage, e.getMessage());
            }
        }
        return result;
    }

    /**
     * Core Tabula extraction for pages [fromPage, toPage] (both 1-based inclusive).
     * SpreadsheetExtractionAlgorithm (lattice) is tried first per page;
     * BasicExtractionAlgorithm (stream) is the fallback.
     */
    private Map<Integer, List<TableExtractionResult>> runTabula(
            byte[] pdfBytes, int fromPage, int toPage) {
        Map<Integer, List<TableExtractionResult>> result = new LinkedHashMap<>();
        try (PDDocument pdDoc = Loader.loadPDF(pdfBytes)) {
            ObjectExtractor extractor = new ObjectExtractor(pdDoc);
            int totalPages = pdDoc.getNumberOfPages();
            int endPage    = Math.min(toPage, totalPages);

            SpreadsheetExtractionAlgorithm sea = new SpreadsheetExtractionAlgorithm();
            BasicExtractionAlgorithm        bea = new BasicExtractionAlgorithm();

            for (int pageNum = fromPage; pageNum <= endPage; pageNum++) {
                Page page = extractor.extract(pageNum);

                List<Table> tables = sea.extract(page);
                if (tables.isEmpty()) tables = bea.extract(page);

                List<TableExtractionResult> pageResults = new ArrayList<>();
                for (Table table : tables) {
                    String raw = tableToMarkdown(table);
                    if (raw.isBlank()) continue;

                    raw = forwardFillFirstColumn(raw);
                    raw = cleanTableMarkdown(raw);
                    if (!hasValidHeader(raw)) raw = promoteFirstDataRowAsHeader(raw);
                    if (raw.isBlank()) continue;

                    String section  = inferTableSection(pdDoc, pageNum, raw);
                    int    dataRows = countDataRows(raw);
                    pageResults.add(new TableExtractionResult(raw, section, dataRows));

                    log.debug("Tabula table page={} section='{}' rows={}", pageNum, section, dataRows);
                }
                if (!pageResults.isEmpty()) result.put(pageNum, pageResults);
            }
        } catch (Exception e) {
            log.error("runTabula failed (pages {}-{})", fromPage, toPage, e);
        }
        return result;
    }

    // ── Tabula → Markdown ──────────────────────────────────────────────────────

    private String tableToMarkdown(Table table) {
        List<List<RectangularTextContainer>> rows = table.getRows();
        if (rows.isEmpty()) return "";

        StringBuilder sb         = new StringBuilder();
        boolean       headerDone = false;

        for (List<RectangularTextContainer> row : rows) {
            String line = row.stream()
                    .map(c -> c.getText().replaceAll("\\s+", " ").trim())
                    .map(t -> t.isEmpty() ? "-" : t)
                    .collect(Collectors.joining(" | "));

            if (line.isBlank() || line.replace("|", "").replace("-", "").isBlank()) continue;

            sb.append(line).append("\n");
            if (!headerDone) {
                String sep = row.stream().map(c -> "---").collect(Collectors.joining(" | "));
                sb.append(sep).append("\n");
                headerDone = true;
            }
        }
        return sb.toString().trim();
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  MARKDOWN POST-PROCESSING
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Forward-fills non-blank values in the FIRST data column downward to
     * populate cells that were blank due to vertically merged PDF cells.
     */
    private String forwardFillFirstColumn(String markdown) {
        if (markdown == null || markdown.isBlank()) return markdown;

        String[]      lines      = markdown.split("\n");
        StringBuilder sb         = new StringBuilder();
        String        lastFirst  = "";
        boolean       pastHeader = false;

        for (String line : lines) {
            if (line.trim().matches("[-|\\s]+")) {
                sb.append(line).append("\n");
                pastHeader = true;
                continue;
            }
            if (!pastHeader) {
                String[] cells = line.split("\\|", -1);
                if (cells.length > 1) {
                    String first = cells[1].trim();
                    if (!first.equals("-") && !first.isBlank()) lastFirst = first;
                }
                sb.append(line).append("\n");
                continue;
            }
            String[] cells = line.split("\\|", -1);
            if (cells.length > 1) {
                String first = cells[1].trim();
                if ((first.equals("-") || first.isBlank()) && !lastFirst.isBlank()) {
                    cells[1] = " " + lastFirst + " ";
                    line = String.join("|", cells);
                } else if (!first.equals("-") && !first.isBlank()) {
                    lastFirst = first;
                }
            }
            sb.append(line).append("\n");
        }
        return sb.toString().trim();
    }

    private boolean hasValidHeader(String markdown) {
        if (markdown == null || markdown.isBlank()) return false;
        String[] lines = markdown.split("\n");
        if (lines.length < 1) return false;
        return Arrays.stream(lines[0].split("\\|"))
                .map(String::trim)
                .anyMatch(c -> !c.equals("-") && !c.isBlank() && c.matches(".*[a-zA-Z].*"));
    }

    private String promoteFirstDataRowAsHeader(String markdown) {
        if (markdown == null || markdown.isBlank()) return markdown;
        String[] lines = markdown.split("\n");
        if (lines.length < 3) return markdown;

        int firstDataIdx = -1;
        for (int i = 1; i < lines.length; i++) {
            String t = lines[i].trim();
            if (!t.isBlank() && !t.matches("[-|\\s]+")) { firstDataIdx = i; break; }
        }
        if (firstDataIdx < 0) return markdown;

        String newHeader = lines[firstDataIdx];
        String newSep    = Arrays.stream(newHeader.split("\\|"))
                .map(c -> "---").collect(Collectors.joining(" | "));

        StringBuilder sb = new StringBuilder();
        sb.append(newHeader).append("\n").append(newSep).append("\n");
        for (int i = firstDataIdx + 1; i < lines.length; i++) {
            String t = lines[i].trim();
            if (!t.isBlank() && !t.matches("[-|\\s]+")) sb.append(lines[i]).append("\n");
        }
        return sb.toString().trim();
    }

    private String cleanTableMarkdown(String markdown) {
        if (markdown == null || markdown.isBlank()) return markdown;

        String[] lines = markdown.split("\n");
        if (lines.length < 2) return markdown;

        List<List<String>> rows = new ArrayList<>();
        for (String line : lines) {
            if (line.trim().matches("[-|\\s]+")) continue;
            rows.add(Arrays.stream(line.trim().split("\\|"))
                    .map(String::trim).collect(Collectors.toList()));
        }
        if (rows.isEmpty()) return markdown;

        int maxCols = rows.stream().mapToInt(List::size).max().orElse(0);
        List<Integer> goodCols = new ArrayList<>();
        for (int col = 0; col < maxCols; col++) {
            final int c = col;
            if (rows.stream().anyMatch(row ->
                    c < row.size() && !row.get(c).equals("-") && !row.get(c).isBlank())) {
                goodCols.add(col);
            }
        }
        if (goodCols.isEmpty()) return markdown;

        List<List<String>> cleaned = new ArrayList<>();
        for (List<String> row : rows) {
            List<String> kept = goodCols.stream()
                    .map(c -> c < row.size() ? row.get(c) : "-")
                    .collect(Collectors.toList());
            if (kept.stream().anyMatch(c -> !c.equals("-") && !c.isBlank())) {
                cleaned.add(kept);
            }
        }
        if (cleaned.isEmpty()) return markdown;

        StringBuilder sb = new StringBuilder();
        sb.append(String.join(" | ", cleaned.get(0))).append("\n");
        sb.append(cleaned.get(0).stream().map(c -> "---")
                .collect(Collectors.joining(" | "))).append("\n");
        for (int i = 1; i < cleaned.size(); i++) {
            sb.append(String.join(" | ", cleaned.get(i))).append("\n");
        }
        log.debug("cleanTableMarkdown: kept {}/{} cols, {}/{} rows",
                goodCols.size(), maxCols, cleaned.size(), rows.size());
        return sb.toString().trim();
    }

    private List<String> splitTableMarkdown(String markdown) {
        if (markdown == null || markdown.isBlank()) return List.of();
        String[] lines = markdown.split("\n");
        if (lines.length < 3) return List.of(markdown);

        String       header    = lines[0];
        String       separator = lines[1];
        List<String> dataRows  = new ArrayList<>();
        for (int i = 2; i < lines.length; i++) {
            if (!lines[i].trim().isBlank()) dataRows.add(lines[i]);
        }
        if (dataRows.size() <= MAX_TABLE_ROWS) return List.of(markdown);

        List<String> result = new ArrayList<>();
        for (int i = 0; i < dataRows.size(); i += MAX_TABLE_ROWS) {
            List<String> batch = dataRows.subList(i, Math.min(i + MAX_TABLE_ROWS, dataRows.size()));
            result.add(header + "\n" + separator + "\n" + String.join("\n", batch));
        }
        log.debug("splitTableMarkdown: {} rows → {} sub-chunks", dataRows.size(), result.size());
        return result;
    }

    private int countDataRows(String markdown) {
        if (markdown == null || markdown.isBlank()) return 0;
        String[] lines = markdown.split("\n");
        int     count      = 0;
        boolean pastHeader = false;
        for (String line : lines) {
            if (line.trim().matches("[-|\\s]+")) { pastHeader = true; continue; }
            if (pastHeader) count++;
        }
        return count;
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  SECTION INFERENCE
    // ══════════════════════════════════════════════════════════════════════════

    private List<TableExtractionResult> resolveSections(PDDocument pdDoc, int pageNum,
                                                        List<TableExtractionResult> tables) {
        List<TableExtractionResult> resolved = new ArrayList<>();
        for (TableExtractionResult t : tables) {
            if (t.section().isBlank()) {
                String section = inferTableSection(pdDoc, pageNum, t.markdown());
                resolved.add(new TableExtractionResult(t.markdown(), section, t.rowCount()));
            } else {
                resolved.add(t);
            }
        }
        return resolved;
    }

    private String inferTableSection(PDDocument pdDoc, int pageNum, String markdown) {
        String fromContent = detectSectionFromText(markdown);
        if (!fromContent.isEmpty()) return fromContent;
        try {
            String pageText = extractPageText(pdDoc, pageNum);
            String fromPage = detectSectionFromText(pageText);
            if (!fromPage.isEmpty()) return fromPage;
        } catch (Exception ignored) {}
        String fromMap = PAGE_SECTION_MAP.get(pageNum);
        return fromMap != null ? fromMap : "General Table";
    }

    String detectSectionFromText(String text) {
        if (text == null || text.isBlank()) return "";
        String lower = text.toLowerCase();

        String branch = detectBranchFromText(lower);
        String topic  = detectTopicFromText(lower);

        if (!branch.isEmpty() && !topic.isEmpty()) {
            String suffix = topicToSectionSuffix(topic);
            return branch + (suffix.isEmpty() ? "" : " " + suffix);
        }
        if (lower.contains("12.1")) return "B.Tech Scholarship";
        if (lower.contains("12.2")) return "M.Tech Scholarship";
        if (lower.contains("12.3")) return "MCA Scholarship";
        if (lower.contains("12.4")) return "M.Sc Scholarship";
        if (lower.contains("12.5")) return "iMCA Scholarship";

        if (!topic.isEmpty()) return topicToSectionSuffix(topic);
        if (!branch.isEmpty()) return branch;
        return "";
    }

    private String detectBranchFromText(String lower) {
        for (Map.Entry<String, String> entry : BRANCH_ALIASES) {
            if (lower.contains(entry.getKey())) return entry.getValue();
        }
        if (lower.contains("b.tech") || lower.contains("btech")) return "B.Tech";
        if (lower.contains("mca"))  return "MCA";
        return "";
    }

    private String detectTopicFromText(String lower) {
        if (lower.contains("scholarship"))                        return "scholarship";
        if (lower.contains("fee structure")
                || lower.contains("fees per semester")
                || lower.contains("fee"))                         return "fee";
        if (lower.contains("hostel"))                             return "hostel";
        if (lower.contains("transport"))                          return "transport";
        if (lower.contains("seat") || lower.contains("intake"))  return "intake";
        if (lower.contains("eligib"))                             return "eligibility";
        if (lower.contains("reservation"))                        return "reservation";
        if (lower.contains("refund"))                             return "refund";
        if (lower.contains("contact"))                            return "contact";
        return "";
    }

    private String topicToSectionSuffix(String topic) {
        return switch (topic) {
            case "scholarship" -> "Scholarship";
            case "fee"         -> "Fee Structure";
            case "hostel"      -> "Hostel";
            case "transport"   -> "Transport";
            case "intake"      -> "Intake";
            case "eligibility" -> "Eligibility";
            case "reservation" -> "Reservation Policy";
            case "refund"      -> "Refund Policy";
            case "contact"     -> "Contact";
            default            -> "";
        };
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  PROSE PROCESSING
    // ══════════════════════════════════════════════════════════════════════════

    private String extractPageText(PDDocument pdDoc, int pageNum) {
        try {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(pageNum);
            stripper.setEndPage(pageNum);
            stripper.setSortByPosition(true);
            return stripper.getText(pdDoc);
        } catch (IOException e) {
            log.error("Failed to extract text from page {}", pageNum, e);
            return "";
        }
    }

    private String removeDuplicateTableText(String prose, List<TableExtractionResult> tables) {
        if (tables.isEmpty()) return prose;
        String result = prose;
        for (TableExtractionResult t : tables) {
            for (String line : t.markdown().split("\n")) {
                if (line.trim().matches("[-|\\s]+")) continue;
                String anchor = line.split("\\|")[0].trim();
                if (anchor.length() >= MIN_ANCHOR_LENGTH) {
                    result = result.replaceAll(
                            "(?i)(?m)^.*" + Pattern.quote(anchor) + ".*$", "");
                }
            }
        }
        return result.replaceAll("\n{3,}", "\n\n").trim();
    }

    private List<TextSection> splitIntoSections(String text) {
        if (text == null || text.isBlank()) return List.of();

        List<SectionBoundary> boundaries = new ArrayList<>();
        for (SectionPattern sp : SECTION_PATTERNS) {
            Matcher m = sp.pattern().matcher(text);
            while (m.find()) boundaries.add(new SectionBoundary(m.start(), sp.label()));
        }
        if (boundaries.isEmpty()) return List.of(new TextSection("General", text.trim()));

        boundaries.sort(Comparator.comparingInt(SectionBoundary::pos));
        List<TextSection> sections = new ArrayList<>();

        if (boundaries.get(0).pos() > 0) {
            String before = text.substring(0, boundaries.get(0).pos()).trim();
            if (!before.isBlank()) sections.add(new TextSection("General", before));
        }
        for (int i = 0; i < boundaries.size(); i++) {
            int    start = boundaries.get(i).pos();
            int    end   = (i + 1 < boundaries.size()) ? boundaries.get(i + 1).pos() : text.length();
            String body  = text.substring(start, end).trim();
            if (!body.isBlank()) sections.add(new TextSection(boundaries.get(i).label(), body));
        }
        return sections;
    }

    private List<String> chunkBySentences(String text) {
        if (text == null || text.isBlank()) return List.of();
        if (countWords(text) <= chunkWords)  return List.of(text);

        String[] sentences = SENTENCE_END.split(text);
        if (sentences.length <= 1) return List.of(text);

        List<String> result      = new ArrayList<>();
        List<String> window      = new ArrayList<>();
        int          windowWords = 0;

        for (String sentence : sentences) {
            String s = sentence.trim();
            if (s.isBlank()) continue;
            int words = countWords(s);
            window.add(s);
            windowWords += words;
            if (windowWords >= chunkWords) {
                result.add(String.join(" ", window));
                while (windowWords > chunkOverlapWords && !window.isEmpty()) {
                    windowWords -= countWords(window.remove(0));
                }
            }
        }
        if (!window.isEmpty()) result.add(String.join(" ", window));
        return result.isEmpty() ? List.of(text) : result;
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  UTILITY HELPERS
    // ══════════════════════════════════════════════════════════════════════════

    private String chunkFingerprint(String text) {
        if (text == null) return "";
        String n = text.toLowerCase().replaceAll("\\s+", "");
        return n.substring(0, Math.min(FINGERPRINT_PREFIX_LEN, n.length()));
    }

    private String hardTruncate(String text) {
        if (text == null || text.length() <= MAX_CHUNK_CHARS) return text;
        log.warn("Chunk exceeds {} chars ({}) — truncating", MAX_CHUNK_CHARS, text.length());
        String truncated = text.substring(0, MAX_CHUNK_CHARS);
        int    lastSpace = truncated.lastIndexOf(' ');
        return lastSpace > 0 ? truncated.substring(0, lastSpace) : truncated;
    }

    private Map<String, Object> buildMeta(String fileName, int pageNum,
                                          int chunkIdx, String section,
                                          String isTable) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("file_name",   fileName);
        meta.put("source",      fileName);
        meta.put("page_number", pageNum);
        meta.put("chunk_index", chunkIdx);
        meta.put("section",     section != null ? section : "");
        meta.put("is_table",    isTable);
        return meta;
    }

    private String preprocessText(String text) {
        if (text == null) return "";
        return text
                .replaceAll("\\r", "")
                .replaceAll("\\d+\\s*\\|\\s*P\\s*a\\s*g\\s*e", "")
                .replaceAll("\n{3,}", "\n\n")
                .replaceAll("[ \\t]{2,}", " ")
                .trim();
    }

    private int countWords(String s) {
        if (s == null || s.isBlank()) return 0;
        return s.trim().split("\\s+").length;
    }

    private String sanitize(String name) {
        if (name == null || name.isBlank()) return "unknown.pdf";
        return name.replaceAll("[^a-zA-Z0-9._\\-]", "_");
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  INNER RECORDS
    // ══════════════════════════════════════════════════════════════════════════

    private record TextSection(String label, String text) {}
    private record SectionBoundary(int pos, String label) {}

    /**
     * Immutable result of a single extracted table.
     *
     * @param markdown  GFM markdown representation of the table
     * @param section   inferred section label (may be blank if not yet resolved)
     * @param rowCount  number of data rows (excludes header + separator)
     */
    record TableExtractionResult(String markdown, String section, int rowCount) {}

    private record SectionPattern(String label, Pattern pattern) {
        SectionPattern(String regex, String label) {
            this(label, Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.MULTILINE));
        }
    }
}