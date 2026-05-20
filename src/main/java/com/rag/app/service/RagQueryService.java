package com.rag.app.service;

import com.rag.app.model.RagModels.AnswerResponse;
import com.rag.app.model.RagModels.SourceReference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * RAG Query Service — retrieval + generation pipeline.
 *
 * Pipeline:
 *  1.  Normalise   → spell-fix, branch-alias canonicalisation
 *  2.  Detect      → branch, topic, subject hint, course code, lab/eval flags
 *  3.  Vector search → primary threshold; fallback if 0 hits
 *  4.  Keyword search → section-scoped SQL ILIKE
 *  5.  Deduplicate → fingerprint merge
 *  6.  Junk filter → drop TOC chunks / stubs
 *  7.  Branch filter → drop chunks labelled for other branches;
 *                      keep shared sections for branch-row extraction
 *  8.  Subject/Lab filter → lab chunks only when user asks "lab";
 *                           guarded against branch-name false positives
 *  9.  Course-code filter → exact code match when supplied
 * 10.  MMR rerank → diversity + table/eval boost; topic-mismatch penalty
 * 11.  LLM call
 * 12.  Clean → strip source refs, detect ANSWER_NOT_FOUND
 *
 * Key fixes vs previous version:
 *  - BRANCH_TOKENS blocklist prevents program names being mistaken for subject hints
 *  - extractSubjectHint fallback now skips branch/program tokens entirely
 *  - buildKeyPhrase correctly uses branch+topic when subjectHint is empty
 *  - branchFilter keeps shared sections (Fee Structure, Scholarship, etc.) so
 *    exact table-row extraction can select the requested branch
 *  - mmrRerank adds topic-mismatch penalty (e.g. eligibility chunk for fee query)
 *  - subjectLabFilter guarded against branch-name false positives
 *  - buildContext now prefixes a [BRANCH] tag so LLM knows which table row to read
 *  - System prompt strengthened for shared-table row extraction
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagQueryService {

    private final VectorStore               vectorStore;
    private final ChatModel                 chatModel;
    private final DocumentManagementService docService;

    // ── Tuning knobs ───────────────────────────────────────────────────────────

    @Value("${rag.similarity.threshold:0.45}")
    private double similarityThreshold;

    @Value("${rag.similarity.threshold.fallback:0.28}")
    private double fallbackThreshold;

    @Value("${rag.similarity.top-k:5}")
    private int topK;

    @Value("${rag.rerank.final-k:2}")
    private int finalK;

    @Value("${rag.rerank.mmr-lambda:0.55}")
    private double mmrLambda;

    // ── Constants ──────────────────────────────────────────────────────────────

    private static final int MIN_CHUNK_LENGTH = 40;

    private static final List<String> TOC_SIGNATURES = List.of(
            "content details", "page #", "--- | --- | ---\n12.", "| page #");

    private static final List<String> LAB_INDICATORS = List.of(
            " lab", " laboratory", " practical", " lab record",
            " lab test", "lab session", "viva", "practicals");

    /**
     * Sections that aggregate data from ALL programs with no branch prefix.
     * They must stay in the candidate set because many admission facts (fees,
     * hostel, intake, contact) live only in mixed-program tables.
     */
    private static final Set<String> SHARED_SECTIONS = Set.of(
            "fee structure", "fees", "program fees", "tuition fee", "fee details",
            "scholarship", "scholarships", "scholarship details",
            "hostel", "hostel fees", "hostel facility",
            "transport", "transport fees", "bus facility",
            "contact", "contact details", "contact us",
            "loan", "education loan",
            "refund", "refund policy", "cancellation",
            "documents", "document required", "required documents",
            "reservation", "reservation policy",
            "selection", "selection process",
            "general", "general table",
            "program intake", "intake", "pg intake",
            "placement", "placement details");

    /**
     * Tokens that represent branch/program names and must NOT be treated
     * as subject hints. These corrupt the keyword phrase when mistakenly
     * identified as a subject.
     */
    private static final Set<String> BRANCH_TOKENS = Set.of(
            "btech", "mtech", "mca", "imca", "msc", "phd",
            "cse", "ece", "eee", "cst", "eie",
            "lateral", "integrated", "entry", "admission",
            "tech", "engineering", "science", "computer",
            "electronics", "electrical", "instrumentation",
            "b", "m", "i", "pg", "ug");

    // ── Stop words ─────────────────────────────────────────────────────────────

    private static final Set<String> STOPWORDS = Set.of(
            "a","an","the","is","are","was","were","be","been","being","have","has",
            "had","do","does","did","will","would","could","should","may","might",
            "shall","can","need","dare","ought","used","to","of","in","for","on",
            "with","at","by","from","as","into","through","during","before","after",
            "above","below","between","and","but","or","nor","so","yet","both",
            "either","neither","not","no","only","same","than","too","very","just",
            "about","what","which","who","when","where","why","how","that","this",
            "these","those","it","its","itself","tell","me","give","show","much",
            "many","any","all","each","every","some","such","please","get","list",
            "know","want","provide","information","details","explain","describe");

    // ══════════════════════════════════════════════════════════════════════════
    //  BRANCH REGISTRY
    // ══════════════════════════════════════════════════════════════════════════

    public enum Branch {
        BTECH_CSE    ("B.Tech(CSE)",    List.of("b.tech(cse)","btech cse","b.tech cse","cse","computer science engineering","cs engineering")),
        BTECH_ECE    ("B.Tech(ECE)",    List.of("b.tech(ece)","btech ece","b.tech ece","ece","electronics communication","electronics and communication")),
        BTECH_EEE    ("B.Tech(EEE)",    List.of("b.tech(eee)","btech eee","b.tech eee","eee","electrical electronics","electrical and electronics")),
        BTECH_CST    ("B.Tech(CST)",    List.of("b.tech(cst)","btech cst","b.tech cst","cst","computer science technology")),
        BTECH_EIE    ("B.Tech(EIE)",    List.of("b.tech(eie)","btech eie","b.tech eie","eie","electronics instrumentation","electronics and instrumentation")),
        BTECH_LATERAL("B.Tech Lateral", List.of("b.tech lateral","btech lateral","lateral entry","lateral admission")),
        MCA          ("MCA",            List.of(" mca ","master of computer applications","master in computer")),
        IMCA         ("iMCA",           List.of(" imca ","integrated mca","i mca")),
        MTECH        ("M.Tech",         List.of("m.tech","mtech","master of technology")),
        MSC          ("M.Sc",           List.of("m.sc","msc","master of science")),
        PHD          ("Ph.D",           List.of("ph.d","phd","doctor of philosophy","research program")),
        BTECH        ("B.Tech",         List.of("b.tech","btech"));

        public final String       canonical;
        public final List<String> aliases;
        Branch(String canonical, List<String> aliases) {
            this.canonical = canonical; this.aliases = aliases;
        }
    }

    private enum DocumentScope {
        ADMISSION,
        MCA_CURRICULUM,
        ANY
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  SYSTEM PROMPT
    // ══════════════════════════════════════════════════════════════════════════

    private static final String SYSTEM_PROMPT = """
            You are a grounded Q&A assistant for a university admissions brochure and
            curriculum documents covering B.Tech(CSE/ECE/EEE/CST/EIE), B.Tech Lateral,
            MCA, iMCA, M.Tech, M.Sc, and Ph.D programs.

            MANDATORY RULES (no exceptions):
            1.  GROUNDING — Use ONLY information explicitly stated in CONTEXT. No inference.
            2.  NOT FOUND — If the answer isn't in CONTEXT, output exactly: ANSWER_NOT_FOUND
            3.  NO SOURCE MENTIONS — Never say "document", "PDF", "brochure",
                "source", "resource", "context", "knowledge base", or "[1]".
            4.  CONCISE — 1–5 sentences, or a compact formatted list. No filler.
            5.  NO REPETITION — Never state the same fact twice.
            6.  NO CROSS-ROW MERGING — Report each program's data on its own line.
            7.  BRANCH ISOLATION — All programs are independent namespaces. MCA ≠ iMCA.
                B.Tech ≠ B.Tech Lateral. Never cross-use data between programs.
            8.  NUMBER ACCURACY — Quote exact numbers from CONTEXT for the specified branch.
            9.  TABLE ROW EXTRACTION — When CONTEXT contains a table with multiple program rows
                and the question specifies a branch (shown as [BRANCH: X] in the context header),
                extract ONLY the row(s) matching that branch. Ignore all other rows.
                If no matching row exists in the table, output: ANSWER_NOT_FOUND
            10. TABLE AUTHORITY — When CONTEXT has both table and prose, the table wins.
            11. NO BRANCH INJECTION — If no branch is mentioned, don't add one.
            12. TOC CHUNKS — Chunks listing only section names/page numbers have no factual
                data — ignore them entirely.
            13. SUBJECT vs LAB — Theory subject ≠ its lab. If question doesn't say "lab",
                use only theory chunks. If it says "lab", use only lab chunks.
            14. EVALUATION FORMAT — For marks/evaluation questions, use this exact format:
                Component: value
                (one per line, e.g. Attendance: 10 / End-Term: 50 / Total: 100)
                Never use a markdown table for evaluation.
            15. CREDITS FORMAT — Credit: <value from CONTEXT>
            16. COURSE CODE PRECISION — Course codes that differ by one digit are different subjects.
            17. TABLE READING — Read each row left-to-right matching headers exactly.
                Never skip columns or borrow values from adjacent rows.
            18. SHARED TABLE RULE — If the context has a fee/scholarship/hostel table listing
                many programs and the [BRANCH] tag names one specific program, report ONLY
                that program's fee. If B.Tech is asked and the table shows B.Tech fee as
                a distinct row, report that row. Never report PG fees for a UG question.
            """;

    private static final String USER_TEMPLATE = """
            %sCONTEXT (internal — never cite or reference this):
            ─────────────────────────────────────────────────
            %s
            ─────────────────────────────────────────────────
            QUESTION: %s
            ANSWER (factual, properly formatted, no source mentions):
            """;

    // ══════════════════════════════════════════════════════════════════════════
    //  MAIN QUERY PIPELINE
    // ══════════════════════════════════════════════════════════════════════════

    public AnswerResponse query(String question) {
        if (question == null || question.isBlank()) return noContextResponse();
        log.info("RAG query: '{}'", question);

        String normQ = normalise(question);

        Branch  detectedBranch = detectBranch(normQ);
        String  topic          = detectTopic(normQ);
        String  subjectHint    = extractSubjectHint(normQ);
        String  courseCode     = extractCourseCode(question);
        boolean asksAboutLab   = asksAboutLab(normQ);
        boolean asksEvaluation = asksEvaluation(normQ);
        DocumentScope scope    = detectDocumentScope(normQ, topic, subjectHint,
                courseCode, asksAboutLab, asksEvaluation);

        log.info("branch='{}' topic='{}' subject='{}' code='{}' lab={} eval={} scope={}",
                detectedBranch != null ? detectedBranch.canonical : "none",
                topic, subjectHint, courseCode, asksAboutLab, asksEvaluation, scope);

        Optional<String> semesterSubjectsAnswer = trySemesterSubjectsAnswer(normQ);
        if (semesterSubjectsAnswer.isPresent()) {
            log.info("Answered semester subjects directly; skipped retrieval and LLM call");
            return new AnswerResponse(semesterSubjectsAnswer.get(), true, List.of());
        }

        Optional<String> curriculumDetailAnswer = tryExactCurriculumDetailAnswer(
                normQ, topic, subjectHint, courseCode, asksAboutLab);
        if (curriculumDetailAnswer.isPresent()) {
            log.info("Answered curriculum detail directly from MCA chunks; skipped retrieval and LLM call");
            return new AnswerResponse(curriculumDetailAnswer.get(), true, List.of());
        }

        // ── Step 1: Fast keyword path for exact brochure tables ───────────────
        String keyPhrase = buildKeyPhrase(detectedBranch, topic, subjectHint, courseCode);
        List<Document> keywordHits = keyPhrase.isBlank()
                ? List.of()
                : docService.keywordSearch(keyPhrase,
                detectedBranch != null ? detectedBranch.canonical : null,
                topic);
        keywordHits = documentScopeFilter(keywordHits, scope);

        Optional<String> exactCourseAnswer = tryExactCourseTableAnswer(
                junkFilter(keywordHits), normQ, topic, subjectHint, courseCode);
        if (exactCourseAnswer.isPresent()) {
            log.info("Answered course fact from keyword table path; skipped vector search and LLM call");
            return new AnswerResponse(exactCourseAnswer.get(), true, buildSources(keywordHits));
        }

        if (asksEvaluation) {
            Optional<String> exactEvaluationAnswer = tryExactEvaluationAnswer(
                    junkFilter(keywordHits), subjectHint, courseCode, asksAboutLab);
            if (exactEvaluationAnswer.isPresent()) {
                log.info("Answered evaluation scheme from keyword chunk; skipped vector search and LLM call");
                return new AnswerResponse(exactEvaluationAnswer.get(), true, buildSources(keywordHits));
            }
        }

        if (canUseFastTablePath(detectedBranch, topic, subjectHint, courseCode, keywordHits)) {
            List<Document> fastDocs = junkFilter(keywordHits);
            Optional<String> exactTableAnswer = tryExactTableAnswer(fastDocs, detectedBranch, topic);
            if (exactTableAnswer.isPresent()) {
                log.info("Answered from keyword table path; skipped vector search and LLM call");
                return new AnswerResponse(exactTableAnswer.get(), true, buildSources(fastDocs));
            }
        }

        // ── Step 2: Vector search ──────────────────────────────────────────────
        List<Document> vectorHits = shouldSkipVectorSearch(keywordHits, scope, topic, subjectHint, courseCode)
                ? List.of()
                : similaritySearch(question, similarityThreshold);
        if (vectorHits.isEmpty() && keywordHits.isEmpty()) {
            log.info("Primary search 0 hits — retrying at fallback threshold {}", fallbackThreshold);
            vectorHits = similaritySearch(question, fallbackThreshold);
            if (vectorHits.size() > 6) vectorHits = vectorHits.subList(0, 6);
        }

        log.debug("Vector hits: {}, keyword hits: {} (phrase: '{}')",
                vectorHits.size(), keywordHits.size(), keyPhrase);

        // ── Steps 3–9: Filter pipeline ─────────────────────────────────────────
        List<Document> merged          = documentScopeFilter(deduplicate(vectorHits, keywordHits), scope);
        List<Document> nonJunk         = junkFilter(merged);
        List<Document> branchFiltered  = branchFilter(nonJunk, detectedBranch);
        List<Document> subjectFiltered = subjectLabFilter(branchFiltered, subjectHint, courseCode, asksAboutLab);
        List<Document> topicFiltered   = asksEvaluation ? evaluationFilter(subjectFiltered) : subjectFiltered;
        List<Document> codeFiltered    = courseCode.isEmpty()
                ? topicFiltered
                : courseCodeFilter(topicFiltered, courseCode);

        // ── Step 10: MMR rerank ────────────────────────────────────────────────
        List<Document> finalDocs = mmrRerank(
                codeFiltered, normQ, detectedBranch, topic, subjectHint, asksEvaluation);

        if (log.isDebugEnabled()) {
            log.debug("Sending {} chunks to LLM:", finalDocs.size());
            finalDocs.forEach(d -> log.debug("  page={} section='{}' is_table={} preview='{}'",
                    metaStr(d, "page_number", "?"), metaStr(d, "section", ""),
                    metaStr(d, "is_table", "false"),
                    d.getText().substring(0, Math.min(120, d.getText().length()))));
        }

        if (finalDocs.isEmpty()) {
            log.warn("No relevant context for: '{}'", question);
            return noContextResponse();
        }

        if (asksEvaluation) {
            Optional<String> exactEvaluationAnswer = tryExactEvaluationAnswer(
                    finalDocs, subjectHint, courseCode, asksAboutLab);
            if (exactEvaluationAnswer.isPresent()) {
                log.info("Answered directly from evaluation scheme chunk; skipped LLM call");
                return new AnswerResponse(exactEvaluationAnswer.get(), true, buildSources(finalDocs));
            }
        }

        Optional<String> exactTableAnswer = tryExactTableAnswer(finalDocs, detectedBranch, topic);
        if (exactTableAnswer.isPresent()) {
            log.info("Answered directly from matching table row; skipped LLM call");
            return new AnswerResponse(exactTableAnswer.get(), true, buildSources(finalDocs));
        }

        Optional<String> finalExactCourseAnswer = tryExactCourseTableAnswer(
                finalDocs, normQ, topic, subjectHint, courseCode);
        if (finalExactCourseAnswer.isPresent()) {
            log.info("Answered directly from matching course table row; skipped LLM call");
            return new AnswerResponse(finalExactCourseAnswer.get(), true, buildSources(finalDocs));
        }

        // ── Step 11: Build context & call LLM ─────────────────────────────────
        String branchHint = detectedBranch != null
                ? "BRANCH IN FOCUS: " + detectedBranch.canonical + "\n"
                : "";
        String context = buildContext(finalDocs, detectedBranch);
        log.debug("LLM context:\n{}", context);

        String raw;
        try {
            raw = ChatClient.builder(chatModel).build()
                    .prompt()
                    .system(SYSTEM_PROMPT)
                    .user(USER_TEMPLATE.formatted(branchHint, context, question))
                    .call()
                    .content();
        } catch (Exception e) {
            log.error("LLM call failed for question: '{}'", question, e);
            return new AnswerResponse(
                    "An error occurred while generating the answer. Please try again.",
                    false, buildSources(finalDocs));
        }

        log.debug("LLM raw output: '{}'", raw);

        if (isNotFound(raw)) return notInContextResponse(finalDocs);

        String clean = cleanAnswer(raw);
        return clean.isBlank()
                ? notInContextResponse(finalDocs)
                : new AnswerResponse(clean, true, buildSources(finalDocs));
    }

    public void streamQuery(String question,
                            Consumer<String> onToken,
                            Consumer<AnswerResponse> onComplete,
                            Consumer<Throwable> onError) {
        try {
            if (question == null || question.isBlank()) {
                AnswerResponse response = noContextResponse();
                onToken.accept(response.answer());
                onComplete.accept(response);
                return;
            }

            String normQ = normalise(question);

            Branch  detectedBranch = detectBranch(normQ);
            String  topic          = detectTopic(normQ);
            String  subjectHint    = extractSubjectHint(normQ);
            String  courseCode     = extractCourseCode(question);
            boolean asksAboutLab   = asksAboutLab(normQ);
            boolean asksEvaluation = asksEvaluation(normQ);
            DocumentScope scope    = detectDocumentScope(normQ, topic, subjectHint,
                    courseCode, asksAboutLab, asksEvaluation);

            Optional<String> semesterSubjectsAnswer = trySemesterSubjectsAnswer(normQ);
            if (semesterSubjectsAnswer.isPresent()) {
                AnswerResponse response = new AnswerResponse(semesterSubjectsAnswer.get(), true, List.of());
                onToken.accept(response.answer());
                onComplete.accept(response);
                return;
            }

            Optional<String> curriculumDetailAnswer = tryExactCurriculumDetailAnswer(
                    normQ, topic, subjectHint, courseCode, asksAboutLab);
            if (curriculumDetailAnswer.isPresent()) {
                AnswerResponse response = new AnswerResponse(curriculumDetailAnswer.get(), true, List.of());
                onToken.accept(response.answer());
                onComplete.accept(response);
                return;
            }

            String keyPhrase = buildKeyPhrase(detectedBranch, topic, subjectHint, courseCode);
            List<Document> keywordHits = keyPhrase.isBlank()
                    ? List.of()
                    : docService.keywordSearch(keyPhrase,
                    detectedBranch != null ? detectedBranch.canonical : null,
                    topic);
            keywordHits = documentScopeFilter(keywordHits, scope);

            Optional<String> exactCourseAnswer = tryExactCourseTableAnswer(
                    junkFilter(keywordHits), normQ, topic, subjectHint, courseCode);
            if (exactCourseAnswer.isPresent()) {
                AnswerResponse response = new AnswerResponse(
                        exactCourseAnswer.get(), true, buildSources(keywordHits));
                onToken.accept(response.answer());
                onComplete.accept(response);
                return;
            }

            if (asksEvaluation) {
                Optional<String> exactEvaluationAnswer = tryExactEvaluationAnswer(
                        junkFilter(keywordHits), subjectHint, courseCode, asksAboutLab);
                if (exactEvaluationAnswer.isPresent()) {
                    AnswerResponse response = new AnswerResponse(
                            exactEvaluationAnswer.get(), true, buildSources(keywordHits));
                    onToken.accept(response.answer());
                    onComplete.accept(response);
                    return;
                }
            }

            if (canUseFastTablePath(detectedBranch, topic, subjectHint, courseCode, keywordHits)) {
                List<Document> fastDocs = junkFilter(keywordHits);
                Optional<String> exactTableAnswer = tryExactTableAnswer(fastDocs, detectedBranch, topic);
                if (exactTableAnswer.isPresent()) {
                    AnswerResponse response = new AnswerResponse(
                            exactTableAnswer.get(), true, buildSources(fastDocs));
                    onToken.accept(response.answer());
                    onComplete.accept(response);
                    return;
                }
            }

            List<Document> vectorHits = shouldSkipVectorSearch(keywordHits, scope, topic, subjectHint, courseCode)
                    ? List.of()
                    : similaritySearch(question, similarityThreshold);
            if (vectorHits.isEmpty() && keywordHits.isEmpty()) {
                vectorHits = similaritySearch(question, fallbackThreshold);
                if (vectorHits.size() > 6) vectorHits = vectorHits.subList(0, 6);
            }

            List<Document> merged          = documentScopeFilter(deduplicate(vectorHits, keywordHits), scope);
            List<Document> nonJunk         = junkFilter(merged);
            List<Document> branchFiltered  = branchFilter(nonJunk, detectedBranch);
            List<Document> subjectFiltered = subjectLabFilter(branchFiltered, subjectHint, courseCode, asksAboutLab);
            List<Document> topicFiltered   = asksEvaluation ? evaluationFilter(subjectFiltered) : subjectFiltered;
            List<Document> codeFiltered    = courseCode.isEmpty()
                    ? topicFiltered
                    : courseCodeFilter(topicFiltered, courseCode);

            List<Document> finalDocs = mmrRerank(
                    codeFiltered, normQ, detectedBranch, topic, subjectHint, asksEvaluation);

            if (finalDocs.isEmpty()) {
                AnswerResponse response = noContextResponse();
                onToken.accept(response.answer());
                onComplete.accept(response);
                return;
            }

            if (asksEvaluation) {
                Optional<String> exactEvaluationAnswer = tryExactEvaluationAnswer(
                        finalDocs, subjectHint, courseCode, asksAboutLab);
                if (exactEvaluationAnswer.isPresent()) {
                    AnswerResponse response = new AnswerResponse(
                            exactEvaluationAnswer.get(), true, buildSources(finalDocs));
                    onToken.accept(response.answer());
                    onComplete.accept(response);
                    return;
                }
            }

            Optional<String> exactTableAnswer = tryExactTableAnswer(finalDocs, detectedBranch, topic);
            if (exactTableAnswer.isPresent()) {
                AnswerResponse response = new AnswerResponse(
                        exactTableAnswer.get(), true, buildSources(finalDocs));
                onToken.accept(response.answer());
                onComplete.accept(response);
                return;
            }

            Optional<String> finalExactCourseAnswer = tryExactCourseTableAnswer(
                    finalDocs, normQ, topic, subjectHint, courseCode);
            if (finalExactCourseAnswer.isPresent()) {
                AnswerResponse response = new AnswerResponse(
                        finalExactCourseAnswer.get(), true, buildSources(finalDocs));
                onToken.accept(response.answer());
                onComplete.accept(response);
                return;
            }

            String branchHint = detectedBranch != null
                    ? "BRANCH IN FOCUS: " + detectedBranch.canonical + "\n"
                    : "";
            String context = buildContext(finalDocs, detectedBranch);
            StringBuilder generated = new StringBuilder();

            ChatClient.builder(chatModel).build()
                    .prompt()
                    .system(SYSTEM_PROMPT)
                    .user(USER_TEMPLATE.formatted(branchHint, context, question))
                    .stream()
                    .content()
                    .doOnNext(token -> {
                        generated.append(token);
                        onToken.accept(token);
                    })
                    .doOnError(onError)
                    .doOnComplete(() -> {
                        String raw = generated.toString();
                        AnswerResponse response = isNotFound(raw)
                                ? notInContextResponse(finalDocs)
                                : new AnswerResponse(cleanAnswer(raw), true, buildSources(finalDocs));
                        onComplete.accept(response);
                    })
                    .subscribe(token -> { }, onError);
        } catch (Exception e) {
            onError.accept(e);
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  NORMALISATION
    // ══════════════════════════════════════════════════════════════════════════

    private String normalise(String question) {
        if (question == null) return "  ";
        String q = question.toLowerCase()
                .replaceAll("b\\.?\\s*tech\\s*\\(?\\s*cse\\s*\\)?", "b.tech(cse)")
                .replaceAll("b\\.?\\s*tech\\s*\\(?\\s*ece\\s*\\)?", "b.tech(ece)")
                .replaceAll("b\\.?\\s*tech\\s*\\(?\\s*eee\\s*\\)?", "b.tech(eee)")
                .replaceAll("b\\.?\\s*tech\\s*\\(?\\s*cst\\s*\\)?", "b.tech(cst)")
                .replaceAll("b\\.?\\s*tech\\s*\\(?\\s*eie\\s*\\)?", "b.tech(eie)")
                .replaceAll("b\\.?\\s*tech\\s+lateral", "b.tech lateral")
                .replaceAll("lateral\\s+entry|lateral\\s+admission", "b.tech lateral")
                .replaceAll("b[-\\s]*tech", "b.tech")
                .replaceAll("m[-\\s]*tech", "m.tech")
                .replaceAll("\\bimca\\b|integrated\\s+mca|i\\s+mca", " imca ")
                .replaceAll("\\bmca\\b", " mca ")
                .replaceAll("m[-\\s]*sc\\.?\\b", "m.sc")
                .replaceAll("ph[-\\s]*\\.?\\s*d\\.?\\b", "ph.d")
                .replaceAll("scolar(ship)?|scholer(ship)?|schollar(ship)?", "scholarship")
                .replaceAll("eligiblity|elgibility", "eligibility")
                .replaceAll("\\bfees\\b", "fee")
                .replaceAll("\\blab\\b", " lab ")
                .replaceAll("\\blaboratory\\b", " lab ")
                .replaceAll("\\bpractical\\b", " lab ");
        return " " + q.trim() + " ";
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  BRANCH / TOPIC / SUBJECT / CODE DETECTION
    // ══════════════════════════════════════════════════════════════════════════

    Branch detectBranch(String normQ) {
        if (normQ == null || normQ.isBlank()) return null;
        for (Branch b : Branch.values())
            for (String alias : b.aliases)
                if (normQ.contains(alias)) return b;
        return null;
    }

    String detectTopic(String q) {
        if (q == null) return "";
        if (q.contains("scholarship"))                                          return "scholarship";
        if (q.contains("fee") || q.contains("tuition") || q.contains("cost")) return "fee";
        if (q.contains("eligib"))                                               return "eligibility";
        if (q.contains("hostel"))                                               return "hostel";
        if (q.contains("transport"))                                            return "transport";
        if (q.contains("seat") || q.contains("intake"))                         return "intake";
        if (q.contains("contact"))                                              return "contact";
        if (q.contains("loan"))                                                 return "loan";
        if (q.contains("refund") || q.contains("cancel"))                       return "refund";
        if (q.contains("document") || q.contains("certificate")
                || q.contains("allotment") || q.contains("migration")
                || q.contains("clc") || q.contains("transfer certificate"))     return "document";
        if (q.contains("reserv"))                                               return "reservation";
        if (q.contains("select") || q.contains("suat")
                || q.contains("counsel") || q.contains("merit"))                return "selection";
        if (q.contains("rank") || q.contains("cutoff"))                         return "selection";
        if (q.contains("placement") || q.contains("job"))                       return "placement";
        if (q.contains("rent"))                                                  return "hostel";
        if (q.contains("calendar") || q.contains("important date")
                || q.contains("schedule"))                                      return "calendar";
        if (q.contains("withdraw") || q.contains("leave the institution"))       return "withdrawal";
        if (q.contains("evaluat") || q.contains("assessment")
                || q.contains("mark distribution") || q.contains("marks distribution")
                || q.contains("evaluation scheme"))                              return "evaluation";
        if (q.contains("syllabus") || q.contains("module")
                || q.contains("topic") || q.contains("curriculum")
                || q.contains("course information") || q.contains("subject information")
                || q.contains("unit"))                                           return "syllabus";
        if (q.contains("credit") || q.contains("marks") || q.contains("total mark")
                || q.contains("course code") || q.contains("subject code")
                || q.contains("category")
                || q.contains("wch") || q.contains("l-t-p")
                || q.contains("ltp") || q.contains("lecture")
                || q.contains("how many credits"))                              return "credits";
        if (q.contains("semester") || q.contains("sem "))                       return "semester";
        if (q.contains("textbook") || q.contains("reference book")
                || q.contains("books"))                                          return "books";
        if (q.contains("teaching scheme") || q.contains("teaching plan"))         return "teaching_scheme";
        if (q.contains("objective") || q.contains("prerequisite")
                || q.contains("pre-requisite") || q.contains("pre requisit"))     return "objective";
        if (q.contains("course code") || q.contains("subject code"))             return "course_code";
        if (q.contains("duration") || q.contains("years"))                      return "program";
        if (q.contains("program") || q.contains("offered"))                     return "intake";
        return "";
    }

    private DocumentScope detectDocumentScope(String normQ, String topic, String subjectHint,
                                              String courseCode, boolean asksAboutLab,
                                              boolean asksEvaluation) {
        String q = normQ != null ? normQ.toLowerCase() : "";

        boolean curriculumSignal = !courseCode.isEmpty()
                || !subjectHint.isEmpty()
                || asksAboutLab
                || asksEvaluation
                || q.contains("syllabus")
                || q.contains("curriculum")
                || q.contains("module")
                || q.contains("semester")
                || q.contains("credit")
                || q.contains("wch")
                || q.contains("l-t-p")
                || q.contains("ltp")
                || q.contains("course outcome")
                || q.contains("objective")
                || q.contains("prerequisite")
                || q.contains("textbook")
                || q.contains("reference book")
                || q.contains("subject");

        if (curriculumSignal) return DocumentScope.MCA_CURRICULUM;

        Set<String> admissionTopics = Set.of(
                "fee", "scholarship", "eligibility", "hostel", "transport",
                "intake", "contact", "loan", "refund", "document", "reservation",
                "selection", "program", "placement", "calendar", "withdrawal");
        if (topic != null && admissionTopics.contains(topic)) return DocumentScope.ADMISSION;

        if (q.contains("admission") || q.contains("brochure")) return DocumentScope.ADMISSION;
        return DocumentScope.ANY;
    }

    /**
     * Extracts a subject hint from the normalised query.
     *
     * Known-subjects list covers the common curriculum subjects. For anything
     * outside that list, the fallback tokeniser builds a hint from the first
     * meaningful 2+ token run — but explicitly skips branch/program name tokens
     * (BRANCH_TOKENS), stop words, and topic-level words so that queries like
     * "what is the fee for B.Tech?" don't produce subjectHint = "btech".
     */
    String extractSubjectHint(String normQ) {
        if (normQ == null || normQ.isBlank()) return "";
        String[] knownSubjects = {
                "mathematics for computer applications",
                "problem solving & programming using c",
                "problem solving and programming",
                "database management systems lab",
                "database management systems",
                "software engineering & uml lab",
                "software engineering & uml",
                "software engineering and uml",
                "computer organization & architecture",
                "computer organization and architecture",
                "human values & professional ethics",
                "language & communication skills",
                "language and communication skills",
                "design & analysis of algorithms lab",
                "design & analysis of algorithms",
                "design and analysis of algorithms",
                "web application development lab",
                "web application development",
                "e-commerce & knowledge management",
                "e-commerce and knowledge management",
                "oop using java lab",
                "oop using java",
                "object oriented programming",
                "operating systems lab",
                "operating systems",
                "data structures lab",
                "data structures",
                "computer networks",
                "data mining & data warehousing",
                "data mining and data warehousing",
                "theory of computation",
                "software testing",
                "internet of things",
                "machine learning",
                "compiler design",
                "cloud computing",
                "cryptography & internet security",
                "cryptography and internet security",
                "artificial intelligence",
                "soft computing",
                "software project management",
                "mobile computing",
                "python programming lab",
                "c programming lab",
                "database management systems lab",
                "software engineering & uml lab",
                "design & analysis of algorithms lab",
                "web application development lab",
                "c programming lab",
                "personality development",
                "soft skills",
                "mathematics",
                "program elective",
                "professional elective",
                "summer internship",
                "project work",
                "industry internship",
                "mooc"
        };
        String q = normQ.toLowerCase();
        for (String s : knownSubjects) if (q.contains(s)) return s;

        Map<String, String> subjectAliases = new LinkedHashMap<>();
        subjectAliases.put(" dbms lab ", "database management systems lab");
        subjectAliases.put(" dbms ", "database management systems");
        subjectAliases.put(" dsa lab ", "data structures lab");
        subjectAliases.put(" data structure lab ", "data structures lab");
        subjectAliases.put(" data structure subject ", "data structures");
        subjectAliases.put(" data structure ", "data structures");
        subjectAliases.put(" dsa ", "data structures");
        subjectAliases.put(" java lab ", "oop using java lab");
        subjectAliases.put(" java ", "oop using java");
        subjectAliases.put(" oop ", "oop using java");
        subjectAliases.put(" os lab ", "operating systems lab");
        subjectAliases.put(" os ", "operating systems");
        subjectAliases.put(" iot ", "internet of things");
        subjectAliases.put(" internet things ", "internet of things");
        subjectAliases.put(" ml ", "machine learning");
        subjectAliases.put(" ai ", "artificial intelligence");
        subjectAliases.put(" cn ", "computer networks");
        subjectAliases.put(" coa ", "computer organization & architecture");
        subjectAliases.put(" se uml lab ", "software engineering & uml lab");
        subjectAliases.put(" se uml ", "software engineering & uml");
        subjectAliases.put(" uml lab ", "software engineering & uml lab");
        subjectAliases.put(" daa lab ", "design & analysis of algorithms lab");
        subjectAliases.put(" daa ", "design & analysis of algorithms");
        subjectAliases.put(" wad lab ", "web application development lab");
        subjectAliases.put(" wad ", "web application development");
        subjectAliases.put(" cd ", "compiler design");
        subjectAliases.put(" toc ", "theory of computation");
        subjectAliases.put(" crypto ", "cryptography & internet security");
        subjectAliases.put(" cryptography ", "cryptography & internet security");
        subjectAliases.put(" security ", "cryptography & internet security");
        subjectAliases.put(" cloud ", "cloud computing");
        subjectAliases.put(" python ", "python programming lab");
        subjectAliases.put(" mobile ", "mobile computing");
        for (Map.Entry<String, String> alias : subjectAliases.entrySet()) {
            if (q.contains(alias.getKey())) return alias.getValue();
        }

        // Fallback: first meaningful 2+ token run that isn't a branch/program/topic token
        // Topic words that should NOT become subject hints
        Set<String> topicWords = Set.of(
                "fee", "fees", "scholarship", "eligibility", "hostel", "transport",
                "intake", "seat", "contact", "loan", "refund", "document", "reservation",
                "selection", "placement", "duration", "evaluation", "marks", "assessment",
                "credit", "syllabus", "module", "curriculum", "objective", "prerequisite",
                "admission", "program", "course", "offered", "rank", "cutoff", "years",
                "information", "details", "subject", "subjects", "structure", "policy",
                "criteria", "requirement");

        String[] tokens = q.trim().split("\\s+");
        StringBuilder sb  = new StringBuilder();
        int           run = 0;
        for (String t : tokens) {
            String clean = t.replaceAll("[^a-z0-9]", "");
            boolean skip = clean.length() < 3
                    || STOPWORDS.contains(clean)
                    || BRANCH_TOKENS.contains(clean)
                    || topicWords.contains(clean);
            if (!skip) {
                if (run > 0) sb.append(" ");
                sb.append(clean);
                run++;
            } else {
                // Reset run only if we haven't started accumulating yet
                if (run == 0) {
                    sb.setLength(0);
                } else if (run >= 2) {
                    // We have a valid 2+ token run — stop here
                    break;
                } else {
                    // run == 1 but next token is a skip word — reset
                    sb.setLength(0);
                    run = 0;
                }
            }
        }
        String hint = sb.toString().trim();
        // Only accept hints that are at least 4 chars and not a branch/topic token
        return (hint.length() >= 4 && !BRANCH_TOKENS.contains(hint) && !topicWords.contains(hint))
                ? hint : "";
    }

    String extractCourseCode(String question) {
        if (question == null) return "";
        Matcher m = Pattern.compile("\\b([A-Z]{2,3}\\d{4})\\b").matcher(question.toUpperCase());
        return m.find() ? m.group(1) : "";
    }

    boolean asksAboutLab(String normQ) {
        if (normQ == null) return false;
        for (String indicator : LAB_INDICATORS) if (normQ.contains(indicator)) return true;
        return false;
    }

    boolean asksEvaluation(String normQ) {
        if (normQ == null) return false;
        String q = normQ.toLowerCase();
        return q.contains("evaluat")
                || q.contains("marking scheme")
                || q.contains("mark distribution")
                || q.contains("marks distribution");
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  KEYWORD PHRASE BUILDER
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Builds the keyword search phrase.
     *
     * Priority:
     *  1. Course code  → search by exact code (most precise)
     *  2. subjectHint  → "B.Tech data structures" (subject + branch)
     *  3. topic        → "B.Tech fee" (topic + branch)
     *  4. branch only  → "B.Tech"
     *  5. topic only   → "fee"
     *  6. empty        → skip keyword search
     *
     * With the subjectHint fix (BRANCH_TOKENS blocklist), topic queries like
     * "fee for B.Tech" now correctly produce subjectHint="" and fall to case 3,
     * generating the phrase "B.Tech fee" instead of the old "B.Tech btech".
     */
    private String buildKeyPhrase(Branch branch, String topic, String subjectHint, String courseCode) {
        if (!courseCode.isEmpty()) return courseCode;
        String prog = branch != null ? branch.canonical.trim() : "";
        if (!subjectHint.isEmpty()) {
            String topicSuffix = "evaluation".equals(topic) ? " evaluation" : "";
            return prog.isEmpty() ? subjectHint + topicSuffix : prog + " " + subjectHint + topicSuffix;
        }
        if (!prog.isEmpty() && !topic.isEmpty()) return prog + " " + topic;
        if (!prog.isEmpty()) return prog;
        if (!topic.isEmpty()) return topic;
        return "";
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  FILTER PIPELINE
    // ══════════════════════════════════════════════════════════════════════════

    private List<Document> junkFilter(List<Document> docs) {
        if (docs.isEmpty()) return docs;
        List<Document> clean = docs.stream().filter(d -> {
            String text = d.getText();
            if (text == null) return false;
            String trimmed = text.trim();
            if (trimmed.length() < MIN_CHUNK_LENGTH) return false;
            String lower = trimmed.toLowerCase();
            for (String sig : TOC_SIGNATURES)
                if (lower.contains(sig.toLowerCase())) return false;
            return true;
        }).collect(Collectors.toList());
        return clean.size() >= 2 ? clean : docs;
    }

    /**
     * Branch filter — two-pass logic.
     *
     * Pass 1 (strict): keep only branch-specific sections; exclude shared
     *   multi-program sections (SHARED_SECTIONS). This prevents "Fee Structure"
     *   (which lists all programs) from being used when the user asks about B.Tech.
     *
     * Pass 2 (relaxed): if pass 1 left fewer than 2 docs, fall back to the
     *   original logic that allows shared sections. This handles queries where
     *   the ONLY relevant data is in a shared section.
     */
    private List<Document> branchFilter(List<Document> docs, Branch detectedBranch) {
        if (detectedBranch == null || docs.size() <= 2) return docs;

        // Pass 1: branch-specific chunks only, no shared sections
        List<Document> strict = docs.stream().filter(d -> {
            String section = metaStr(d, "section", "").toLowerCase().trim();
            if (section.isBlank()) return true;                     // no label → keep
            if (SHARED_SECTIONS.contains(section)) return true;     // shared table → keep for row extraction
            if (sectionMatchesBranch(section, detectedBranch)) return true;
            for (Branch other : Branch.values()) {
                if (other == detectedBranch) continue;
                if (sectionMatchesBranch(section, other)) return false;
            }
            return true;
        }).collect(Collectors.toList());

        if (strict.size() >= 2) return strict;

        // Pass 2: allow shared sections as fallback
        List<Document> relaxed = docs.stream().filter(d -> {
            String section = metaStr(d, "section", "").toLowerCase().trim();
            if (section.isBlank() || SHARED_SECTIONS.contains(section)) return true;
            if (sectionMatchesBranch(section, detectedBranch)) return true;
            for (Branch other : Branch.values()) {
                if (other == detectedBranch) continue;
                if (sectionMatchesBranch(section, other)) return false;
            }
            return true;
        }).collect(Collectors.toList());

        return relaxed.size() >= 2 ? relaxed : docs;
    }

    private boolean sectionMatchesBranch(String sectionLower, Branch branch) {
        String canonical = branch.canonical.toLowerCase();
        if (sectionLower.startsWith(canonical)) {
            if (sectionLower.length() == canonical.length()) return true;
            char next = sectionLower.charAt(canonical.length());
            if (!Character.isLetterOrDigit(next)) {
                if (branch == Branch.BTECH) {
                    return !sectionLower.contains("lateral")
                            && !sectionLower.matches("b\\.tech\\([a-z]+\\).*");
                }
                return true;
            }
        }
        return false;
    }

    /**
     * Subject/Lab filter — guards against branch-name false positives.
     *
     * If subjectHint is empty or looks like a branch token, skip filtering
     * entirely. Only engage the filter when the hint is a genuine subject
     * name (i.e. one that is NOT a single branch/program token).
     */
    private List<Document> subjectLabFilter(List<Document> docs, String subjectHint,
                                            String courseCode, boolean asksAboutLab) {
        // Guard: skip if no real subject hint or if hint is a branch token
        if (subjectHint.isEmpty() && courseCode.isEmpty()) return docs;
        if (!subjectHint.isEmpty() && isBranchLikeHint(subjectHint)) return docs;
        if (docs.size() <= 1) return docs;

        List<Document> filtered = docs.stream().filter(d -> {
            String text     = (d.getText() != null ? d.getText() : "").toLowerCase();
            String section  = metaStr(d, "section", "").toLowerCase();
            String combined = section + " " + text;

            boolean chunkIsLab = isLabChunk(combined);
            boolean chunkMatchesSubject = (!subjectHint.isEmpty() && combined.contains(subjectHint.toLowerCase()))
                    || (!courseCode.isEmpty() && combined.contains(courseCode.toLowerCase()));

            if (!chunkMatchesSubject) return true;

            if (asksAboutLab && !chunkIsLab) return false;
            if (!asksAboutLab && chunkIsLab) return false;
            return true;
        }).collect(Collectors.toList());

        return filtered.size() >= 2 ? filtered : docs;
    }

    /**
     * Returns true if the subject hint is just a branch/program abbreviation
     * and should not be used for subject-level filtering.
     */
    private boolean isBranchLikeHint(String hint) {
        String clean = hint.toLowerCase().replaceAll("[^a-z0-9]", "");
        return BRANCH_TOKENS.contains(clean);
    }

    private boolean isLabChunk(String combined) {
        for (String indicator : LAB_INDICATORS)
            if (combined.contains(indicator)) return true;
        return false;
    }

    private List<Document> evaluationFilter(List<Document> docs) {
        if (docs.isEmpty()) return docs;
        List<Document> filtered = docs.stream().filter(d -> {
            String text = d.getText() != null ? d.getText().toLowerCase(Locale.ROOT) : "";
            String section = metaStr(d, "section", "").toLowerCase(Locale.ROOT);
            return isEvaluationChunk(text, section);
        }).collect(Collectors.toList());
        return filtered.isEmpty() ? docs : filtered;
    }

    private List<Document> courseCodeFilter(List<Document> docs, String courseCode) {
        if (courseCode.isEmpty() || docs.size() <= 1) return docs;
        List<Document> filtered = docs.stream().filter(d -> {
            String text    = d.getText() != null ? d.getText().toUpperCase() : "";
            String section = metaStr(d, "section", "").toUpperCase();
            return text.contains(courseCode) || section.contains(courseCode);
        }).collect(Collectors.toList());
        return filtered.isEmpty() ? docs : filtered;
    }

    private List<Document> documentScopeFilter(List<Document> docs, DocumentScope scope) {
        if (docs.isEmpty() || scope == DocumentScope.ANY) return docs;
        List<Document> scoped = docs.stream()
                .filter(d -> fileMatchesScope(metaStr(d, "file_name", ""), scope))
                .collect(Collectors.toList());
        if (scoped.isEmpty()) return docs;

        List<Document> ordered = new ArrayList<>(scoped);
        for (Document d : docs) {
            if (!fileMatchesScope(metaStr(d, "file_name", ""), scope)) {
                ordered.add(d);
            }
        }
        return ordered;
    }

    private boolean shouldSkipVectorSearch(List<Document> keywordHits, DocumentScope scope, String topic,
                                           String subjectHint, String courseCode) {
        if (keywordHits == null || keywordHits.isEmpty()) return false;
        if (!subjectHint.isBlank() || !courseCode.isBlank()) return true;
        Set<String> admissionTopics = Set.of(
                "fee", "scholarship", "eligibility", "hostel", "transport",
                "intake", "contact", "loan", "refund", "document", "reservation",
                "selection", "program", "placement", "calendar", "withdrawal");
        if (scope == DocumentScope.ADMISSION && admissionTopics.contains(topic)) return true;
        return keywordHits.stream().anyMatch(d -> "true".equals(metaStr(d, "is_table", "false")));
    }

    private boolean fileMatchesScope(String fileName, DocumentScope scope) {
        String f = fileName == null ? "" : fileName.toLowerCase();
        return switch (scope) {
            case ADMISSION -> f.contains("admission-brochure")
                    || f.contains("admission_brochure")
                    || f.contains("brochure");
            case MCA_CURRICULUM -> f.contains("mca_2024")
                    || f.contains("mca 2024")
                    || f.contains("onwards");
            case ANY -> true;
        };
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  VECTOR SEARCH
    // ══════════════════════════════════════════════════════════════════════════

    private List<Document> similaritySearch(String question, double threshold) {
        try {
            return vectorStore.similaritySearch(SearchRequest.builder()
                    .query(question).topK(topK).similarityThreshold(threshold).build());
        } catch (Exception e) {
            if (isOllamaUnavailable(e)) {
                log.warn("Vector search skipped because Ollama is unavailable at {}",
                        "http://localhost:11434");
            } else {
                log.error("Vector search failed at threshold {}", threshold, e);
            }
            return List.of();
        }
    }

    private boolean isOllamaUnavailable(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String text = String.valueOf(current.getMessage()).toLowerCase(Locale.ROOT);
            if (text.contains("connection refused") || text.contains("localhost:11434")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  DEDUPLICATION
    // ══════════════════════════════════════════════════════════════════════════

    private List<Document> deduplicate(List<Document> primary, List<Document> secondary) {
        Map<String, Document> seen = new LinkedHashMap<>();
        for (Document d : primary)   seen.putIfAbsent(fingerprint(d.getText()), d);
        for (Document d : secondary) seen.putIfAbsent(fingerprint(d.getText()), d);
        return new ArrayList<>(seen.values());
    }

    private String fingerprint(String text) {
        return text == null ? "" : text.toLowerCase().replaceAll("\\s+", " ").trim();
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  MMR RERANKING
    //
    //  Key improvement vs previous version:
    //   • Topic-mismatch PENALTY: if the query topic is "fee" but the chunk's
    //     section contains eligibility/objective/syllabus keywords, the chunk
    //     gets a negative boost so it ranks below genuinely relevant chunks.
    //   • Table boost still applies but only when BOTH branch AND topic match.
    //   • Pre-tokenise ALL docs once before the selection loop (unchanged).
    // ══════════════════════════════════════════════════════════════════════════

    private List<Document> mmrRerank(List<Document> docs, String normQ,
                                     Branch branch, String topic,
                                     String subjectHint, boolean asksEvaluation) {
        if (docs.isEmpty())   return List.of();
        if (docs.size() == 1) return docs;

        Set<String> queryTokens = contentTokens(normQ);
        int         maxScore    = Math.max(1, queryTokens.size() * 3);

        Map<Document, Set<String>> docTokens = new IdentityHashMap<>();
        for (Document d : docs) docTokens.put(d, rawTokens(d.getText()));

        String branchLower = branch != null ? branch.canonical.toLowerCase() : "";
        String topicLower  = topic.toLowerCase();
        String subjLower   = subjectHint.toLowerCase();

        // Mismatch keywords per topic — if section contains any of these and
        // topic does NOT match, apply a penalty
        Map<String, List<String>> topicMismatchKeywords = Map.of(
                "fee",          List.of("eligib", "objective", "prerequisite", "syllabus", "module", "evaluation"),
                "eligibility",  List.of("fee", "hostel", "transport", "placement", "evaluation"),
                "scholarship",  List.of("eligib", "fee structure", "hostel", "evaluation"),
                "evaluation",   List.of("eligib", "fee", "hostel", "transport", "intake"),
                "syllabus",     List.of("fee", "eligib", "hostel", "transport", "intake"),
                "intake",       List.of("fee", "eligib", "evaluation", "syllabus")
        );
        List<String> mismatchKeys = topicMismatchKeywords.getOrDefault(topicLower, List.of());

        Map<Document, Double> relevance = new IdentityHashMap<>();
        for (Document d : docs) {
            Set<String> dTok    = docTokens.get(d);
            double      base    = (double) scoreTokens(dTok, queryTokens) / maxScore;
            boolean     isTable = "true".equals(metaStr(d, "is_table", "false"));
            String      section = metaStr(d, "section", "").toLowerCase();
            String      content = d.getText() != null ? d.getText().toLowerCase() : "";
            boolean     isLab   = isLabChunk(section + " " + content);
            boolean     isEval  = isEvaluationChunk(content, section);

            double boost = 0.0;

            // Topic-mismatch penalty: chunk section strongly suggests a different topic
            if (!topicLower.isEmpty()) {
                boolean sectionMismatch = mismatchKeys.stream()
                        .anyMatch(kw -> section.contains(kw));
                if (sectionMismatch) {
                    boost -= 0.30;
                }
            }

            if (isTable) {
                boolean looksToc = TOC_SIGNATURES.stream()
                        .anyMatch(s -> content.contains(s.toLowerCase()));
                if (looksToc) {
                    boost -= 0.20;
                } else {
                    boolean mb = !branchLower.isEmpty() && branch != null
                            && sectionMatchesBranch(section, branch);
                    boolean mt = !topicLower.isEmpty() && section.contains(topicLower);
                    // Only boost when BOTH branch and topic match the section
                    if (mb && mt) boost += 0.30;
                    else if (mb)  boost += 0.05;  // branch match alone: minimal boost
                    if (asksEvaluation && isEval) boost += 0.20;
                }
            }

            if (!subjLower.isEmpty() && (section.contains(subjLower) || content.contains(subjLower)))
                boost += 0.10;

            relevance.put(d, Math.min(1.0, Math.max(-0.5, base + boost)));
        }

        // MMR selection
        List<Document> selected   = new ArrayList<>();
        List<Document> candidates = new ArrayList<>(docs);

        while (selected.size() < finalK && !candidates.isEmpty()) {
            Document best      = null;
            double   bestScore = Double.NEGATIVE_INFINITY;
            for (Document cand : candidates) {
                double rel    = relevance.getOrDefault(cand, 0.0);
                double maxSim = selected.isEmpty() ? 0.0 : selected.stream()
                        .mapToDouble(s -> jaccardSets(docTokens.get(cand), docTokens.get(s)))
                        .max().orElse(0.0);
                double mmrScore = mmrLambda * rel - (1.0 - mmrLambda) * maxSim;
                if (mmrScore > bestScore) { bestScore = mmrScore; best = cand; }
            }
            if (best != null) { selected.add(best); candidates.remove(best); }
            else { candidates.stream().limit(finalK - selected.size()).forEach(selected::add); break; }
        }

        // Post-sort: eval tables first → topic-matching tables → prose → TOC last
        selected.sort(Comparator.comparingInt(d -> {
            boolean isTable  = "true".equals(metaStr(d, "is_table", "false"));
            String  sec      = metaStr(d, "section", "").toLowerCase();
            String  content  = d.getText() != null ? d.getText().toLowerCase() : "";
            boolean looksToc = TOC_SIGNATURES.stream().anyMatch(s -> content.contains(s.toLowerCase()));
            if (looksToc) return 5;
            if (isTable) {
                if (asksEvaluation && isEvaluationChunk(content, sec)) return 0;
                boolean mb = branch != null && sectionMatchesBranch(sec, branch);
                boolean mt = !topicLower.isEmpty() && sec.contains(topicLower);
                if (mb && mt) return 1;
                if (mb || mt) return 2;
                return 3;
            }
            return 4;
        }));

        return selected;
    }

    private boolean isEvaluationChunk(String contentLower, String sectionLower) {
        return (contentLower.contains("attendance")
                && (contentLower.contains("end-term") || contentLower.contains("end term")
                || contentLower.contains("mid-term") || contentLower.contains("mid term")
                || contentLower.contains("viva") || contentLower.contains("lab record")
                || contentLower.contains("teacher") || contentLower.contains("assessment")))
                || sectionLower.contains("evaluation");
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  SIMILARITY / SCORING HELPERS
    // ══════════════════════════════════════════════════════════════════════════

    private double jaccardSets(Set<String> a, Set<String> b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return 0.0;
        long intersection = a.stream().filter(b::contains).count();
        long union        = a.size() + b.size() - intersection;
        return union == 0 ? 0.0 : (double) intersection / union;
    }

    private int scoreTokens(Set<String> docTok, Set<String> queryTok) {
        if (docTok == null || queryTok == null) return 0;
        return (int) queryTok.stream().filter(docTok::contains).count();
    }

    private Set<String> rawTokens(String text) {
        if (text == null) return Set.of();
        return Arrays.stream(text.toLowerCase().split("\\s+"))
                .map(w -> w.replaceAll("[^a-z0-9.(]", ""))
                .filter(w -> w.length() > 1)
                .collect(Collectors.toSet());
    }

    private Set<String> contentTokens(String question) {
        return Arrays.stream(question.toLowerCase().split("\\s+"))
                .map(w -> w.replaceAll("[^a-z0-9.(]", ""))
                .filter(w -> w.length() > 1 && !STOPWORDS.contains(w))
                .collect(Collectors.toSet());
    }

    private boolean hasEnoughEvidence(List<Document> docs, String normQ, Branch branch,
                                      String topic, String subjectHint, String courseCode) {
        if (docs.isEmpty()) return false;
        String all = docs.stream()
                .map(d -> (metaStr(d, "section", "") + " " + (d.getText() != null ? d.getText() : "")))
                .collect(Collectors.joining("\n"))
                .toLowerCase();

        if (!courseCode.isEmpty() && all.contains(courseCode.toLowerCase())) return true;
        if (!subjectHint.isEmpty() && all.contains(subjectHint.toLowerCase())) return true;
        if (branch != null && !topic.isEmpty() && all.contains(topic.toLowerCase())
                && (all.contains(branch.canonical.toLowerCase())
                || docs.stream().anyMatch(d -> sectionMatchesBranch(metaStr(d, "section", "").toLowerCase(), branch)))) {
            return true;
        }
        if (!topic.isEmpty() && all.contains(topic.toLowerCase())) return true;

        Set<String> queryTokens = contentTokens(normQ).stream()
                .filter(t -> t.length() > 2)
                .collect(Collectors.toSet());
        if (queryTokens.isEmpty()) return true;
        int matched = scoreTokens(rawTokens(all), queryTokens);
        return matched >= Math.min(3, queryTokens.size());
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  DETERMINISTIC TABLE ANSWERS
    // ══════════════════════════════════════════════════════════════════════════

    private Optional<String> tryExactCurriculumDetailAnswer(String normQ, String topic,
                                                            String subjectHint, String courseCode,
                                                            boolean asksAboutLab) {
        if ((subjectHint == null || subjectHint.isBlank()) && (courseCode == null || courseCode.isBlank())) {
            return Optional.empty();
        }

        String q = normQ == null ? "" : normQ.toLowerCase(Locale.ROOT);
        boolean wantsEvaluation = asksEvaluation(q);
        boolean wantsCredit = q.contains("credit") || "credits".equals(topic);
        boolean wantsSyllabus = q.contains("syllabus") || q.contains("module") || "syllabus".equals(topic);
        boolean wantsObjective = q.contains("objective");
        boolean wantsPrerequisite = q.contains("pre-requisite") || q.contains("prerequisite") || q.contains("pre requisit");
        boolean wantsTeachingScheme = q.contains("teaching scheme") || q.contains("teaching plan")
                || "teaching_scheme".equals(topic);

        if (!wantsEvaluation && !wantsCredit && !wantsSyllabus
                && !wantsObjective && !wantsPrerequisite && !wantsTeachingScheme) {
            return Optional.empty();
        }

        List<Document> docs = junkFilter(docService.findMcaCourseChunks(subjectHint, courseCode, asksAboutLab));
        if (docs.isEmpty()) return Optional.empty();

        if (wantsEvaluation) {
            Optional<String> answer = tryExactEvaluationAnswer(docs, subjectHint, courseCode, asksAboutLab);
            if (answer.isPresent()) return answer;
        }
        if (wantsCredit) {
            Optional<String> answer = tryExactCourseTableAnswer(docs, normQ, "credits", subjectHint, courseCode);
            if (answer.isPresent()) return answer;
        }
        if (wantsObjective) {
            Optional<String> answer = extractCourseInfoField(docs, subjectHint, courseCode, "objectives");
            if (answer.isPresent()) return answer;
        }
        if (wantsPrerequisite) {
            Optional<String> answer = extractCourseInfoField(docs, subjectHint, courseCode, "pre-requisites");
            if (answer.isPresent()) return answer;
        }
        if (wantsTeachingScheme) {
            Optional<String> answer = extractCourseInfoField(docs, subjectHint, courseCode, "teaching scheme");
            if (answer.isPresent()) return answer;
        }
        if (wantsSyllabus) {
            int module = detectModuleNumber(q);
            if (module > 0) {
                Optional<String> answer = extractModuleSyllabus(docs, subjectHint, courseCode, module);
                if (answer.isPresent()) return answer;
            }
            Optional<String> modules = extractModuleChoices(docs, subjectHint, courseCode);
            if (modules.isPresent()) return modules;
        }
        return Optional.empty();
    }

    private Optional<String> extractCourseInfoField(List<Document> docs, String subjectHint,
                                                    String courseCode, String wantedField) {
        for (Document doc : docs) {
            if (!docMatchesCourse(doc, subjectHint, courseCode)) continue;
            for (List<String> row : markdownRows(doc.getText())) {
                if (row.size() < 2) continue;
                String label = normalizeProgramCell(row.get(0));
                if (fieldMatches(label, wantedField)) {
                    String value = row.subList(1, row.size()).stream()
                            .map(String::trim)
                            .filter(s -> !s.isBlank())
                            .collect(Collectors.joining(" "));
                    if (!value.isBlank()) return Optional.of(displayFieldLabel(wantedField) + ": " + value);
                }
            }

            String text = doc.getText();
            if (text == null) continue;
            Matcher matcher = Pattern.compile("(?is)\\b" + Pattern.quote(wantedField).replace("\\ ", "\\s+")
                            + "\\b\\s*[:\\-]?\\s*(.+?)(?=\\b(objectives?|pre\\s*-?\\s*requisites?|teaching\\s+scheme|evaluation\\s+scheme|detailed\\s+syllabus)\\b|$)")
                    .matcher(text);
            if (matcher.find()) {
                String value = matcher.group(1).replaceAll("\\s+", " ").trim();
                if (!value.isBlank()) return Optional.of(displayFieldLabel(wantedField) + ": " + value);
            }
        }
        return Optional.empty();
    }

    private boolean fieldMatches(String label, String wantedField) {
        String wanted = normalizeProgramCell(wantedField);
        if (wanted.equals("pre requisites")) {
            return label.contains("pre requisite") || label.contains("prerequisite");
        }
        return label.contains(wanted);
    }

    private String displayFieldLabel(String field) {
        return switch (field) {
            case "objectives" -> "Objectives";
            case "pre-requisites" -> "Pre-Requisites";
            case "teaching scheme" -> "Teaching Scheme";
            default -> field;
        };
    }

    private Optional<String> extractModuleChoices(List<Document> docs, String subjectHint, String courseCode) {
        Map<Integer, String> modules = new TreeMap<>();
        for (Document doc : docs) {
            if (!docMatchesCourse(doc, subjectHint, courseCode)) continue;
            collectModuleRows(doc.getText(), modules);
        }
        if (modules.isEmpty()) return Optional.empty();
        return Optional.of("Please choose a module:\n" + modules.keySet().stream()
                .map(i -> "Module " + i)
                .collect(Collectors.joining("\n")));
    }

    private Optional<String> extractModuleSyllabus(List<Document> docs, String subjectHint,
                                                   String courseCode, int module) {
        Map<Integer, String> modules = new TreeMap<>();
        for (Document doc : docs) {
            if (!docMatchesCourse(doc, subjectHint, courseCode)) continue;
            collectModuleRows(doc.getText(), modules);
        }
        String value = modules.get(module);
        return value == null || value.isBlank() ? Optional.empty() : Optional.of(value);
    }

    private void collectModuleRows(String text, Map<Integer, String> modules) {
        if (text == null || text.isBlank()) return;
        for (List<String> row : markdownRows(text)) {
            if (row.size() < 2) continue;
            Matcher module = Pattern.compile("(?i)module\\s*-?\\s*(\\d+)").matcher(row.get(0));
            if (!module.find()) continue;
            int number = Integer.parseInt(module.group(1));
            String topics = row.get(1).replaceAll("\\s+", " ").trim();
            String hours = row.size() > 2 ? row.get(2).replaceAll("\\s+", " ").trim() : "";
            if (topics.isBlank()) continue;
            String value = "Module-" + number + ": " + topics
                    + (hours.isBlank() ? "" : "\nHours: " + hours);
            modules.putIfAbsent(number, value);
        }

        Matcher block = Pattern.compile("(?is)module\\s*-?\\s*(\\d+)\\s+(.+?)(?=\\s+module\\s*-?\\s*\\d+\\b|\\s+text\\s+books?|\\s+reference\\s+books?|$)")
                .matcher(text);
        while (block.find()) {
            int number = Integer.parseInt(block.group(1));
            String topics = block.group(2).replaceAll("\\s+", " ").trim();
            if (topics.isBlank() || topics.toLowerCase(Locale.ROOT).contains("module-#")) continue;
            modules.putIfAbsent(number, "Module-" + number + ": " + topics);
        }
    }

    private int detectModuleNumber(String q) {
        if (q == null) return -1;
        Matcher matcher = Pattern.compile("\\bmodule\\s*-?\\s*(\\d+)\\b").matcher(q);
        if (matcher.find()) return Integer.parseInt(matcher.group(1));
        if (q.contains("first module") || q.contains("module one")) return 1;
        if (q.contains("second module") || q.contains("module two")) return 2;
        if (q.contains("third module") || q.contains("module three")) return 3;
        if (q.contains("fourth module") || q.contains("module four")) return 4;
        if (q.contains("fifth module") || q.contains("module five")) return 5;
        if (q.contains("sixth module") || q.contains("module six")) return 6;
        return -1;
    }

    private boolean docMatchesCourse(Document doc, String subjectHint, String courseCode) {
        String text = doc != null && doc.getText() != null ? doc.getText().toLowerCase(Locale.ROOT) : "";
        String section = doc != null ? metaStr(doc, "section", "").toLowerCase(Locale.ROOT) : "";
        String all = section + " " + text;
        if (courseCode != null && !courseCode.isBlank()
                && all.contains(courseCode.toLowerCase(Locale.ROOT))) return true;
        return subjectHint != null && !subjectHint.isBlank()
                && normalizeProgramCell(all).contains(normalizeProgramCell(subjectHint));
    }

    private Optional<String> trySemesterSubjectsAnswer(String normQ) {
        if (normQ == null || normQ.isBlank()) return Optional.empty();
        String q = normQ.toLowerCase(Locale.ROOT);
        if (!(q.contains("subject") || q.contains("course"))) return Optional.empty();

        int semester = detectSemesterNumber(q);
        if (semester < 1 || semester > 4) return Optional.empty();

        boolean wantsTheory = q.contains("theory");
        boolean wantsPractical = q.contains("practical") || q.contains("lab");
        if (wantsTheory == wantsPractical) return Optional.empty();

        String semesterLabel = "Semester " + toRoman(semester);
        List<Document> curriculumDocs = docService.findMcaCurriculumStructure(semesterLabel);
        List<String> subjects = extractSemesterSubjects(curriculumDocs, semesterLabel,
                wantsTheory ? "THEORY" : "PRACTICAL");
        if (subjects.isEmpty()) return Optional.empty();

        String title = semesterLabel + " " + (wantsTheory ? "Theory" : "Practical") + " Subjects:";
        String answer = title + "\n" + String.join("\n", subjects);

        if (wantsTheory) {
            List<String> electiveNames = subjects.stream()
                    .filter(s -> s.toLowerCase(Locale.ROOT).contains("elective"))
                    .collect(Collectors.toList());
            List<String> electives = extractElectiveOptions(docService.findMcaElectives(), electiveNames);
            if (!electives.isEmpty()) {
                answer += "\n\nElective options:\n" + String.join("\n", electives);
            }
        }
        return Optional.of(answer);
    }

    private int detectSemesterNumber(String q) {
        if (q.matches(".*\\b(1st|first|sem\\s*1|semester\\s*i|semester\\s*1|1\\s*(st)?\\s*sem).*")) return 1;
        if (q.matches(".*\\b(2nd|second|sem\\s*2|semester\\s*ii|semester\\s*2|2\\s*(nd)?\\s*sem).*")) return 2;
        if (q.matches(".*\\b(3rd|third|sem\\s*3|semester\\s*iii|semester\\s*3|3\\s*(rd)?\\s*sem).*")) return 3;
        if (q.matches(".*\\b(4th|fourth|sem\\s*4|semester\\s*iv|semester\\s*4|4\\s*(th)?\\s*sem).*")) return 4;
        return -1;
    }

    private List<String> extractSemesterSubjects(List<Document> docs, String semesterLabel, String mode) {
        Map<String, String> subjects = new LinkedHashMap<>();
        for (Document doc : docs) {
            extractSemesterSubjectsFromTable(doc.getText(), semesterLabel, mode, subjects);
            extractSemesterSubjectsFromText(doc.getText(), semesterLabel, mode, subjects);
        }
        return new ArrayList<>(subjects.values());
    }

    private void extractSemesterSubjectsFromTable(String text, String semesterLabel,
                                                  String mode, Map<String, String> subjects) {
        List<List<String>> rows = markdownRows(text);
        if (rows.isEmpty()) return;

        boolean semesterSeen = false;
        boolean inMode = false;
        String oppositeMode = "THEORY".equals(mode) ? "PRACTICAL" : "THEORY";

        for (List<String> row : rows) {
            String joined = String.join(" ", row).replaceAll("\\s+", " ").trim();
            String upper = joined.toUpperCase(Locale.ROOT);

            if (rowMentionsSemester(row, semesterLabel)) {
                semesterSeen = true;
                inMode = false;
                continue;
            }
            if (!semesterSeen) continue;
            if (isRepeatedMarker(row, mode)) {
                inMode = true;
                continue;
            }
            if (isRepeatedMarker(row, oppositeMode) || upper.contains("SUB-TOTAL")
                    || upper.matches(".*\\bTOTAL\\b.*") || upper.contains("GRAND TOTAL")) {
                if (inMode) break;
                continue;
            }
            if (!inMode) continue;

            Optional<String> subject = formatCurriculumRow(row);
            subject.ifPresent(value -> subjects.putIfAbsent(value.toLowerCase(Locale.ROOT), value));
        }
    }

    private void extractSemesterSubjectsFromText(String text, String semesterLabel,
                                                 String mode, Map<String, String> subjects) {
        if (text == null || text.isBlank()) return;
        int semStart = findSemesterIndex(text, semesterLabel, 0);
        if (semStart < 0) return;

        int nextSem = nextSemesterIndex(text, semStart + semesterLabel.length());
        String semesterBlock = text.substring(semStart, nextSem > semStart ? nextSem : text.length());
        String upperBlock = semesterBlock.toUpperCase(Locale.ROOT);
        int modeStart = upperBlock.indexOf(mode);
        if (modeStart < 0) return;
        int oppositeStart = upperBlock.indexOf("THEORY".equals(mode) ? "PRACTICAL" : "THEORY", modeStart + mode.length());
        int subTotalStart = upperBlock.indexOf("SUB-TOTAL", modeStart + mode.length());
        int end = Stream.of(oppositeStart, subTotalStart)
                .filter(i -> i > modeStart)
                .min(Integer::compareTo)
                .orElse(semesterBlock.length());

        String modeBlock = semesterBlock.substring(modeStart + mode.length(), end);
        for (String line : modeBlock.split("\\R")) {
            Optional<String> subject = formatCurriculumLine(line);
            subject.ifPresent(value -> subjects.putIfAbsent(value.toLowerCase(Locale.ROOT), value));
        }
    }

    private boolean rowMentionsSemester(List<String> row, String semesterLabel) {
        return row.stream()
                .map(String::trim)
                .anyMatch(cell -> cell.equalsIgnoreCase(semesterLabel));
    }

    private int findSemesterIndex(String text, String semesterLabel, int fromIndex) {
        Matcher matcher = Pattern.compile("\\b" + Pattern.quote(semesterLabel) + "\\b", Pattern.CASE_INSENSITIVE)
                .matcher(text);
        return matcher.find(fromIndex) ? matcher.start() : -1;
    }

    private int nextSemesterIndex(String text, int fromIndex) {
        int next = -1;
        for (String label : List.of("Semester I", "Semester II", "Semester III", "Semester IV")) {
            int idx = findSemesterIndex(text, label, fromIndex);
            if (idx >= 0 && (next < 0 || idx < next)) next = idx;
        }
        return next;
    }

    private boolean isRepeatedMarker(List<String> row, String marker) {
        List<String> nonBlank = row.stream()
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .collect(Collectors.toList());
        return !nonBlank.isEmpty()
                && nonBlank.stream().allMatch(s -> s.equalsIgnoreCase(marker));
    }

    private Optional<String> formatCurriculumRow(List<String> row) {
        if (row.size() < 3) return Optional.empty();
        String category = row.get(0).trim();
        String code = row.get(1).trim();
        String title = row.get(2).trim();
        if (!looksLikeCurriculumCategory(category) || title.isBlank()) return Optional.empty();
        return Optional.of(code.isBlank() ? title : code + " - " + title);
    }

    private Optional<String> formatCurriculumLine(String line) {
        if (line == null) return Optional.empty();
        String normalized = line.replaceAll("\\s+", " ").trim();
        if (normalized.isBlank()) return Optional.empty();
        Matcher coded = Pattern.compile("^(UCR|PCR|UMC|PEL|OOC|PRJ/PSI|VAC|INT)\\s+([A-Z]{2}\\d{4})\\s+(.+?)\\s+\\d+\\s+\\d+\\s+\\d+\\s+\\d+\\s+\\d+\\s+\\d+$", Pattern.CASE_INSENSITIVE)
                .matcher(normalized);
        if (coded.find()) {
            return Optional.of(coded.group(2).trim() + " - " + coded.group(3).trim());
        }
        Matcher noCode = Pattern.compile("^(UCR|PCR|UMC|PEL|OOC|PRJ/PSI|VAC|INT)\\s+(.+?)\\s+\\d+\\s+\\d+\\s+\\d+\\s+\\d+\\s+\\d+\\s+\\d+$", Pattern.CASE_INSENSITIVE)
                .matcher(normalized);
        if (noCode.find()) return Optional.of(noCode.group(2).trim());
        return Optional.empty();
    }

    private boolean looksLikeCurriculumCategory(String value) {
        return Set.of("UCR", "PCR", "UMC", "PEL", "OOC", "PRJ/PSI", "VAC", "INT")
                .contains(value.toUpperCase(Locale.ROOT));
    }

    private List<String> extractElectiveOptions(List<Document> docs, List<String> electiveNames) {
        if (docs.isEmpty() || electiveNames.isEmpty()) return List.of();
        Map<String, String> options = new LinkedHashMap<>();
        Set<String> targetKeys = electiveNames.stream()
                .map(this::normalizeElectiveKey)
                .filter(s -> !s.isBlank())
                .collect(Collectors.toCollection(LinkedHashSet::new));

        for (Document doc : docs) {
            String text = doc.getText();
            if (text == null || text.isBlank()) continue;
            if (!isElectiveListContext(text)) continue;

            String electiveText = electiveListSlice(text);
            for (String targetKey : targetKeys) {
                Matcher sectionStart = electiveHeadingPattern(targetKey).matcher(electiveText);
                while (sectionStart.find()) {
                    int start = sectionStart.end();
                    int end = nextElectiveHeadingIndex(electiveText, start);
                    String section = electiveText.substring(start, end > start ? end : electiveText.length());
                    parseElectiveSection(section, targetKey, options);
                }
            }
        }
        return new ArrayList<>(options.values());
    }

    private String electiveListSlice(String text) {
        Matcher matcher = Pattern.compile("(?i)\\b(list\\s+of\\s+electives|elective\\s*#\\s*and\\s*subjects)\\b")
                .matcher(text);
        return matcher.find() ? text.substring(matcher.start()) : text;
    }

    private Pattern electiveHeadingPattern(String key) {
        String roman = switch (key) {
            case "elective-i" -> "i";
            case "elective-ii" -> "ii";
            case "elective-iii" -> "iii";
            default -> "";
        };
        return Pattern.compile("(?i)\\b(?:program|professional)\\s+elective\\s*[-#:]*\\s*" + roman + "\\b");
    }

    private int nextElectiveHeadingIndex(String text, int fromIndex) {
        Matcher matcher = Pattern.compile("(?i)\\b(?:program|professional)\\s+elective\\s*[-#:]*\\s*(?:iii|ii|i)\\b")
                .matcher(text);
        return matcher.find(fromIndex) ? matcher.start() : -1;
    }

    private void parseElectiveSection(String section, String key, Map<String, String> options) {
        String normalized = section.replace('|', ' ').replaceAll("\\s+", " ").trim();
        Matcher option = Pattern.compile("\\b(CS\\d{4})\\b\\s*[-:]?\\s*(.+?)(?=\\s+CS\\d{4}\\b|$)",
                        Pattern.CASE_INSENSITIVE)
                .matcher(normalized);
        while (option.find()) {
            String code = option.group(1).toUpperCase(Locale.ROOT);
            String title = cleanElectiveTitle(option.group(2));
            if (title.isBlank()) continue;
            String value = electiveDisplayLabel(key) + ": " + code + " " + title;
            options.putIfAbsent(key + ":" + code, value);
        }
    }

    private String cleanElectiveTitle(String rawTitle) {
        if (rawTitle == null) return "";
        return rawTitle.replaceAll("\\s+", " ")
                .replaceFirst("(?i)\\s+(?:program|professional)\\s+elective\\s*[-#:]*\\s*(?:iii|ii|i)\\b.*$", "")
                .replaceFirst("(?i)\\s+code\\s+elective\\s*#.*$", "")
                .replaceFirst("(?i)\\s+elective\\s*#\\s*and\\s*subjects.*$", "")
                .replaceFirst("(?i)\\s+note\\s*:.*$", "")
                .replaceFirst("(?i)\\s+grand\\s+total.*$", "")
                .replaceFirst("(?i)\\s+total.*$", "")
                .trim();
    }

    private boolean isElectiveListContext(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("list of electives")
                || lower.contains("elective # and subjects")
                || lower.contains("elective# and subjects");
    }

    private boolean startsWithCurriculumCategory(String line) {
        if (line == null) return false;
        Matcher matcher = Pattern.compile("^(UCR|PCR|UMC|PEL|OOC|PRJ/PSI|VAC|INT)\\b", Pattern.CASE_INSENSITIVE)
                .matcher(line.trim());
        return matcher.find();
    }

    private String electiveDisplayLabel(String key) {
        return switch (key) {
            case "elective-i" -> "Program Elective - I";
            case "elective-ii" -> "Program Elective - II";
            case "elective-iii" -> "Program Elective - III";
            default -> "Elective";
        };
    }

    private String normalizeElectiveKey(String value) {
        if (value == null) return "";
        String v = value.toLowerCase(Locale.ROOT)
                .replace("professional", "program")
                .replaceAll("\\s+", " ")
                .trim();
        if (v.contains("elective") && (v.contains(" iii") || v.contains("-iii") || v.endsWith("iii"))) return "elective-iii";
        if (v.contains("elective") && (v.contains(" ii") || v.contains("-ii") || v.endsWith("ii"))) return "elective-ii";
        if (v.contains("elective") && (v.contains(" i") || v.contains("-i") || v.endsWith("i"))) return "elective-i";
        return "";
    }

    private String toRoman(int value) {
        return switch (value) {
            case 1 -> "I";
            case 2 -> "II";
            case 3 -> "III";
            case 4 -> "IV";
            default -> String.valueOf(value);
        };
    }

    private boolean canUseFastTablePath(Branch branch, String topic, String subjectHint,
                                        String courseCode, List<Document> keywordHits) {
        if (keywordHits.isEmpty()) return false;
        if (!subjectHint.isEmpty() || !courseCode.isEmpty()) return false;
        if ("hostel".equals(topic)) return true;
        if (branch == null) return false;
        Set<String> exactTopics = Set.of(
                "fee", "intake", "hostel", "transport", "contact", "loan", "refund");
        return topic != null && exactTopics.contains(topic);
    }

    private Optional<String> tryExactTableAnswer(List<Document> docs, Branch branch, String topic) {
        if (topic == null || topic.isBlank()) return Optional.empty();
        Set<String> exactTopics = Set.of(
                "fee", "intake", "hostel", "transport", "contact", "loan", "refund");
        if (!exactTopics.contains(topic)) return Optional.empty();

        for (Document d : docs) {
            if (!"true".equals(metaStr(d, "is_table", "false"))) continue;
            if (branch == null && "hostel".equals(topic)) {
                Optional<String> answer = extractHostelFeeTable(d.getText());
                if (answer.isPresent()) return answer;
                continue;
            }
            if (branch == null) continue;
            Optional<String> answer = extractMatchingTableRow(d.getText(), branch);
            if (answer.isPresent()) return answer;
        }
        return Optional.empty();
    }

    private Optional<String> tryExactCourseTableAnswer(List<Document> docs, String normQ,
                                                       String topic, String subjectHint,
                                                       String courseCode) {
        if (courseCode.isEmpty() && subjectHint.isEmpty()) return Optional.empty();

        for (Document d : docs) {
            if (!"true".equals(metaStr(d, "is_table", "false"))) continue;
            List<List<String>> rows = markdownRows(d.getText());
            if (rows.size() < 2) continue;

            List<String> header = rows.get(0);
            for (int i = 1; i < rows.size(); i++) {
                List<String> row = rows.get(i);
                if (!rowMatchesCourse(row, courseCode, subjectHint)) continue;

                Optional<String> focused = focusedCourseField(row, header, normQ, topic);
                if (focused.isPresent()) return focused;

                List<String> parts = new ArrayList<>();
                for (int c = 0; c < row.size(); c++) {
                    String value = row.get(c).trim();
                    if (value.isBlank() || value.equals("-")) continue;
                    String label = c < header.size() ? header.get(c).trim() : "";
                    if (label.isBlank() || label.equals("-")) parts.add(value);
                    else parts.add(label + ": " + value);
                }
                if (!parts.isEmpty()) return Optional.of(String.join(" / ", parts));
            }
        }
        return Optional.empty();
    }

    private Optional<String> tryExactEvaluationAnswer(List<Document> docs, String subjectHint,
                                                      String courseCode, boolean asksAboutLab) {
        if (docs == null || docs.isEmpty()) return Optional.empty();
        if (subjectHint.isBlank() && courseCode.isBlank()) return Optional.empty();

        for (Document d : docs) {
            String text = d.getText();
            if (text == null || text.isBlank()) continue;

            String section = metaStr(d, "section", "").toLowerCase(Locale.ROOT);
            String content = text.toLowerCase(Locale.ROOT);
            String combined = section + " " + content;

            if (!subjectHint.isBlank() && !combined.contains(subjectHint.toLowerCase(Locale.ROOT))) {
                continue;
            }
            if (!courseCode.isBlank() && !combined.contains(courseCode.toLowerCase(Locale.ROOT))) {
                continue;
            }
            if (asksAboutLab != isLabChunk(combined)) continue;

            Optional<String> answer = extractEvaluationScheme(text);
            if (answer.isPresent()) return answer;
        }
        return Optional.empty();
    }

    private Optional<String> extractEvaluationScheme(String text) {
        if (text == null) return Optional.empty();
        Matcher schemeMatcher = Pattern.compile("(?is)evaluation\\s+scheme(.*)").matcher(text);
        if (!schemeMatcher.find()) return Optional.empty();

        String block = schemeMatcher.group(1);
        Matcher stop = Pattern.compile("(?is)\\b(detailed\\s+syllabus|module-#|experiment-#|text\\s+books?|reference\\s+books?|course\\s+outcomes?)\\b").matcher(block);
        if (stop.find()) block = block.substring(0, stop.start());

        List<String> lines = Arrays.stream(block.split("\\R"))
                .map(String::trim)
                .filter(line -> !line.isBlank())
                .collect(Collectors.toList());
        if (lines.size() < 2) return Optional.empty();

        String labelLine = "";
        String numberLine = "";
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (countNumbers(line) >= 3) {
                numberLine = line;
                if (i > 0) labelLine = lines.get(i - 1);
                break;
            }
        }
        if (labelLine.isBlank() || numberLine.isBlank()) return Optional.empty();

        List<String> labels = evaluationLabels(labelLine);
        List<String> values = numberTokens(numberLine);
        if (labels.size() < 2 || values.size() < 2) return Optional.empty();

        int count = Math.min(labels.size(), values.size());
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            parts.add(labels.get(i) + ": " + values.get(i));
        }
        return Optional.of(String.join("\n", parts));
    }

    private List<String> evaluationLabels(String labelLine) {
        String normalized = labelLine.toLowerCase(Locale.ROOT)
                .replace('’', '\'')
                .replaceAll("\\s+", " ")
                .trim();
        List<String> labels = new ArrayList<>();

        addIfPresent(labels, normalized, "attendance", "Attendance");
        addIfPresent(labels, normalized, "teacher's assessment", "Teacher's Assessment");
        addIfPresent(labels, normalized, "teachers assessment", "Teacher's Assessment");
        addIfPresent(labels, normalized, "teacher assessment", "Teacher's Assessment");
        addIfPresent(labels, normalized, "daily performance", "Daily Performance");
        addIfPresent(labels, normalized, "mid-term", "Mid-Term");
        addIfPresent(labels, normalized, "mid term", "Mid-Term");
        addIfPresent(labels, normalized, "end-term", "End-Term");
        addIfPresent(labels, normalized, "end term", "End-Term");
        addIfPresent(labels, normalized, "lab record", "Lab Record");
        addIfPresent(labels, normalized, "lab test / project", "Lab Test / Project");
        addIfPresent(labels, normalized, "lab test", "Lab Test / Project");
        addIfPresent(labels, normalized, "viva-voce", "Viva-voce");
        addIfPresent(labels, normalized, "viva voce", "Viva-voce");
        addIfPresent(labels, normalized, "total", "Total");
        return labels;
    }

    private void addIfPresent(List<String> labels, String haystack, String needle, String label) {
        if (haystack.contains(needle) && !labels.contains(label)) labels.add(label);
    }

    private int countNumbers(String line) {
        return numberTokens(line).size();
    }

    private List<String> numberTokens(String line) {
        Matcher matcher = Pattern.compile("\\b\\d{1,3}\\b").matcher(line);
        List<String> values = new ArrayList<>();
        while (matcher.find()) values.add(matcher.group());
        return values;
    }

    private List<List<String>> markdownRows(String markdown) {
        if (markdown == null || markdown.isBlank() || !markdown.contains("|")) return List.of();
        return markdown.lines()
                .map(String::trim)
                .filter(line -> line.contains("|"))
                .filter(line -> !line.replace("|", "").replace("-", "").replace(":", "").trim().isBlank())
                .map(this::tableCells)
                .filter(cells -> !cells.isEmpty())
                .collect(Collectors.toList());
    }

    private boolean rowMatchesCourse(List<String> row, String courseCode, String subjectHint) {
        String rowText = String.join(" ", row).toLowerCase();
        if (!courseCode.isEmpty() && rowText.contains(courseCode.toLowerCase())) return true;
        return !subjectHint.isEmpty()
                && normalizeProgramCell(rowText).contains(normalizeProgramCell(subjectHint));
    }

    private Optional<String> focusedCourseField(List<String> row, List<String> header,
                                                String normQ, String topic) {
        String q = normQ != null ? normQ.toLowerCase() : "";
        boolean asksWch = q.contains("wch") || q.contains("weekly contact")
                || q.contains("l-t-p") || q.contains("ltp")
                || q.contains("lecture") || q.contains("tutorial") || q.contains("practical");
        boolean asksCredit = "credits".equals(topic) || q.contains("credit");
        boolean asksCode = q.contains("course code") || q.contains("subject code") || "course_code".equals(topic);
        boolean asksMarks = q.contains("marks") || q.contains("total mark");
        boolean asksCategory = q.contains("category");

        if (!asksWch && !asksCredit && !asksCode && !asksMarks && !asksCategory) return Optional.empty();

        for (int c = 0; c < Math.min(row.size(), header.size()); c++) {
            String label = header.get(c).toLowerCase();
            String value = row.get(c).trim();
            if (value.isBlank() || value.equals("-")) continue;
            if (asksCode && label.equals("code")) {
                return Optional.of("Code: " + value);
            }
            if (asksCategory && label.equals("category")) {
                return Optional.of("Category: " + value);
            }
            if (asksWch && (label.contains("wch") || label.contains("l-t-p") || label.contains("ltp"))) {
                return Optional.of("L-T-P: " + value);
            }
            if (asksCredit && label.contains("credit")) {
                return Optional.of("Credits: " + value);
            }
            if (asksMarks && label.contains("marks")) {
                return Optional.of("Marks: " + value);
            }
        }
        return Optional.empty();
    }

    private Optional<String> extractMatchingTableRow(String markdown, Branch branch) {
        if (markdown == null || markdown.isBlank() || !markdown.contains("|")) return Optional.empty();

        List<List<String>> rows = markdownRows(markdown);
        if (rows.size() < 2) return Optional.empty();

        List<String> header = rows.get(0);
        for (int i = 1; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            int branchCol = matchingBranchColumn(row, branch);
            if (branchCol < 0) continue;

            List<String> parts = new ArrayList<>();
            for (int c = 0; c < row.size(); c++) {
                if (c == branchCol) continue;
                String value = row.get(c).trim();
                if (value.isBlank() || value.equals("-")) continue;
                String label = c < header.size() ? header.get(c).trim() : "";
                if (label.isBlank() || label.equals("-")) {
                    parts.add(value);
                } else {
                    parts.add(label + ": " + value);
                }
            }
            if (!parts.isEmpty()) {
                return Optional.of(branch.canonical + ": " + String.join(" / ", parts));
            }
        }
        return Optional.empty();
    }

    private Optional<String> extractHostelFeeTable(String markdown) {
        if (markdown == null || markdown.isBlank() || !markdown.contains("|")) return Optional.empty();

        List<List<String>> rows = markdownRows(markdown);
        if (rows.size() < 2) return Optional.empty();

        List<String> header = rows.get(0);
        int typeCol = firstHeaderColumn(header,
                "room", "seat", "seated", "occupancy", "type", "category", "particular", "facility");
        int feeCol = firstHeaderColumn(header,
                "fee", "fees", "amount", "rent", "charge", "semester");
        if (typeCol < 0) typeCol = 0;

        Map<String, String> feeLines = new LinkedHashMap<>();
        for (int i = 1; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            if (row.isEmpty() || typeCol >= row.size()) continue;

            String roomType = cleanTableCell(row.get(typeCol));
            String feeValue = feeCol >= 0 && feeCol < row.size()
                    ? row.get(feeCol)
                    : row.stream()
                    .filter(cell -> amountMatcher(cell).find())
                    .reduce((first, second) -> second)
                    .orElse("");
            Optional<String> formattedFee = formatIndianFee(feeValue, markdown);

            if (roomType.isBlank() || formattedFee.isEmpty()) continue;
            if (!looksLikeHostelRoom(roomType)) continue;
            feeLines.putIfAbsent(roomType, roomType + ": " + formattedFee.get());
        }

        if (feeLines.isEmpty()) return Optional.empty();
        return Optional.of("Hostel Fees:\n" + String.join("\n", feeLines.values()));
    }

    private int firstHeaderColumn(List<String> header, String... needles) {
        for (int i = 0; i < header.size(); i++) {
            String label = header.get(i).toLowerCase(Locale.ROOT);
            for (String needle : needles) {
                if (label.contains(needle)) return i;
            }
        }
        return -1;
    }

    private String cleanTableCell(String value) {
        if (value == null) return "";
        return value.replaceAll("\\s+", " ")
                .replaceAll("(?i)^hostel\\s+fees?\\s*[:\\-]?\\s*", "")
                .trim();
    }

    private boolean looksLikeHostelRoom(String value) {
        String normalized = value.toLowerCase(Locale.ROOT);
        return normalized.contains("seat")
                || normalized.contains("seated")
                || normalized.contains("ac")
                || normalized.contains("non-ac")
                || normalized.contains("attached toilet")
                || normalized.contains("room");
    }

    private Optional<String> formatIndianFee(String value, String tableText) {
        Matcher matcher = amountMatcher(value);
        if (!matcher.find()) return Optional.empty();

        String rawAmount = matcher.group(1).replace(",", "");
        long amount;
        try {
            amount = Long.parseLong(rawAmount);
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }

        String lowerValue = value == null ? "" : value.toLowerCase(Locale.ROOT);
        String lowerTable = tableText == null ? "" : tableText.toLowerCase(Locale.ROOT);
        String period = lowerValue.contains("year") || lowerValue.contains("annual")
                ? " per year"
                : (lowerValue.contains("sem") || lowerTable.contains("semester") || lowerTable.contains("sem"))
                ? " per semester"
                : "";
        return Optional.of(String.format(Locale.US, "%,d INR%s", amount, period));
    }

    private Matcher amountMatcher(String value) {
        String text = value == null ? "" : value;
        return Pattern.compile("(?i)(?:rs\\.?|inr|₹)?\\s*(\\d{1,3}(?:,\\d{3})+|\\d{4,7})").matcher(text);
    }

    private List<String> tableCells(String line) {
        String cleaned = line;
        if (cleaned.startsWith("|")) cleaned = cleaned.substring(1);
        if (cleaned.endsWith("|")) cleaned = cleaned.substring(0, cleaned.length() - 1);
        return Arrays.stream(cleaned.split("\\|", -1))
                .map(String::trim)
                .collect(Collectors.toList());
    }

    private int matchingBranchColumn(List<String> row, Branch branch) {
        for (int i = 0; i < row.size(); i++) {
            if (cellMatchesBranch(row.get(i), branch)) return i;
        }
        return -1;
    }

    private boolean cellMatchesBranch(String cell, Branch branch) {
        String normalized = normalizeProgramCell(cell);
        String canonical = normalizeProgramCell(branch.canonical);

        if (branch == Branch.BTECH) {
            return normalized.equals("btech");
        }
        if (branch == Branch.MCA) {
            return normalized.equals("mca") || normalized.contains("masterofcomputerapplications");
        }
        if (branch == Branch.IMCA) {
            return normalized.equals("imca") || normalized.contains("integratedmca");
        }
        if (branch == Branch.BTECH_LATERAL) {
            return normalized.contains("btechlateral") || normalized.contains("lateralentry");
        }
        return normalized.equals(canonical)
                || branch.aliases.stream().map(this::normalizeProgramCell).anyMatch(normalized::contains);
    }

    private String normalizeProgramCell(String value) {
        return value == null ? "" : value.toLowerCase().replaceAll("[^a-z0-9]", "");
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  CONTEXT BUILDER
    // ══════════════════════════════════════════════════════════════════════════

    private String buildContext(List<Document> docs, Branch branch) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < docs.size(); i++) {
            Document d       = docs.get(i);
            String   page    = metaStr(d, "page_number", "?");
            String   section = metaStr(d, "section", "");
            boolean  isTable = "true".equals(metaStr(d, "is_table", "false"));
            String   text    = d.getText() != null ? d.getText() : "";
            boolean  isLab   = isLabChunk(section.toLowerCase() + " " + text.toLowerCase());

            sb.append("[").append(i + 1).append("] ");
            sb.append(isTable ? "[TABLE]" : "[TEXT]");
            if (branch != null) sb.append(" [BRANCH: ").append(branch.canonical).append("]");
            if (isLab) sb.append("[PRACTICAL]");
            if (!section.isBlank()) sb.append(" [").append(section).append("]");
            sb.append(" Page ").append(page).append(":\n");
            sb.append(text.trim()).append("\n\n");
        }
        return sb.toString().trim();
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  ANSWER CLEANING
    // ══════════════════════════════════════════════════════════════════════════

    private String cleanAnswer(String raw) {
        if (raw == null) return "";
        return raw.trim()
                .replaceAll("(?i)\\[SOURCE\\s*\\d+]", "")
                .replaceAll("\\[\\d+]", "")
                .replaceAll("(?i)\\(source\\s*\\d+\\)", "")
                .replaceAll("(?i)according to (the )?(document|pdf|brochure|source|resource|context"
                        + "|provided (text|information))[^,\\.]*[,\\.]?\\s*", "")
                .replaceAll("(?i)as (mentioned|stated|per|described) in (the )?"
                        + "(document|pdf|brochure|source|resource|context|knowledge base)[^,\\.]*[,\\.]?\\s*", "")
                .replaceAll("(?i)(the )?(document|pdf|brochure|source|resource|context|knowledge base) "
                        + "(states?|says?|mentions?|indicates?|shows?)[^,\\.]*,?\\s*", "")
                .replaceAll("(?i)based on (the )?(context|document|pdf|brochure|source|resource|knowledge base"
                        + "|provided (text|information))[^,\\.]*[,\\.]?\\s*", "")
                .replaceAll("(?i)\\b(source|resource):\\s*", "")
                .replaceAll("[ \\t]{2,}", " ")
                .replaceAll("\n{3,}", "\n\n")
                .trim();
    }

    private boolean isNotFound(String raw) {
        if (raw == null || raw.isBlank()) return true;
        String trimmed = raw.trim().toLowerCase();
        return trimmed.equals("answer_not_found") || trimmed.contains("answer_not_found");
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  SOURCE REFERENCES
    // ══════════════════════════════════════════════════════════════════════════

    private List<SourceReference> buildSources(List<Document> docs) {
        return docs.stream()
                .map(d -> new SourceReference(
                        metaStr(d, "file_name", "unknown"),
                        metaInt(d, "page_number", 0),
                        metaDouble(d, "distance", 0.0)))
                .collect(Collectors.toList());
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  CANNED RESPONSES
    // ══════════════════════════════════════════════════════════════════════════

    private AnswerResponse noContextResponse() {
        return new AnswerResponse(
                "I don't have enough information to answer this question. "
                        + "Please ensure the relevant document has been uploaded, "
                        + "or try rephrasing your question.",
                false, List.of());
    }

    private AnswerResponse notInContextResponse(List<Document> hits) {
        return new AnswerResponse(
                "I don't have an answer to this question in the available documents.",
                false, buildSources(hits));
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  METADATA HELPERS
    // ══════════════════════════════════════════════════════════════════════════

    private String metaStr(Document doc, String key, String def) {
        Object v = doc.getMetadata().get(key);
        return v != null ? v.toString() : def;
    }

    private int metaInt(Document doc, String key, int def) {
        try { Object v = doc.getMetadata().get(key); return v != null ? Integer.parseInt(v.toString()) : def; }
        catch (NumberFormatException e) { return def; }
    }

    private double metaDouble(Document doc, String key, double def) {
        try { Object v = doc.getMetadata().get(key); return v != null ? Double.parseDouble(v.toString()) : def; }
        catch (NumberFormatException e) { return def; }
    }
}
