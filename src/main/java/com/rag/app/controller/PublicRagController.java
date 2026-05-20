package com.rag.app.controller;

import com.rag.app.model.RagModels.*;
import com.rag.app.service.DocumentManagementService;
import com.rag.app.service.RagQueryService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@RestController
@RequestMapping("/api/v1/rag/public")
@RequiredArgsConstructor
public class PublicRagController {

    private static final long STREAM_TIMEOUT_MS = 30_000L;

    private final RagQueryService           queryService;
    private final DocumentManagementService docService;

    // ── 1. Query ──────────────────────────────────────────────────────────────
    /**
     * POST /api/rag/public/query
     * Publicly accessible — no authentication required.
     */
    @PostMapping("/query")
    public ResponseEntity<AnswerResponse> query(
            @Valid @RequestBody QuestionRequest request) {
        try {
            return ResponseEntity.ok(queryService.query(request.question()));
        } catch (Exception e) {
            log.error("Query error: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new AnswerResponse(
                            "Error processing query: " + e.getMessage(), false, List.of()));
        }
    }

    @PostMapping(value = "/query/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter queryStream(@Valid @RequestBody QuestionRequest request) {
        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        AtomicBoolean streamOpen = new AtomicBoolean(true);
        emitter.onCompletion(() -> streamOpen.set(false));
        emitter.onTimeout(() -> {
            if (streamOpen.compareAndSet(true, false)) {
                log.warn("Public streaming query timed out");
                sendRawEvent(emitter, "error", "The answer is taking too long. Please try a shorter question or try again.");
                emitter.complete();
            }
        });
        emitter.onError(error -> {
            if (streamOpen.compareAndSet(true, false)) {
                log.warn("Public streaming connection failed: {}", error.getMessage());
            }
        });
        queryService.streamQuery(
                request.question(),
                token -> sendEvent(emitter, streamOpen, "token", token),
                response -> {
                    if (sendEvent(emitter, streamOpen, "done", response)) {
                        streamOpen.set(false);
                        emitter.complete();
                    }
                },
                error -> {
                    if (!streamOpen.compareAndSet(true, false)) return;
                    log.error("Public streaming query error: {}", error.getMessage(), error);
                    sendRawEvent(emitter, "error", "Error processing query: " + error.getMessage());
                    emitter.complete();
                });
        return emitter;
    }

    private boolean sendEvent(SseEmitter emitter, AtomicBoolean streamOpen, String eventName, Object data) {
        if (!streamOpen.get()) return false;
        try {
            emitter.send(SseEmitter.event().name(eventName).data(data));
            return true;
        } catch (Exception e) {
            if (streamOpen.compareAndSet(true, false)) {
                log.warn("Public SSE connection closed while sending '{}': {}", eventName, e.getMessage());
                emitter.complete();
            }
            return false;
        }
    }

    private void sendRawEvent(SseEmitter emitter, String eventName, Object data) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(data));
        } catch (Exception ignored) {
            // The stream is already gone; the state guard prevents repeated logs.
        }
    }

    // ── 2. Health ─────────────────────────────────────────────────────────────
    /**
     * GET /api/rag/public/health
     */
    @GetMapping("/health")
    public ResponseEntity<String> health() {
        long chunks = docService.totalChunks();
        return ResponseEntity.ok("RAG service: UP | Total chunks: " + chunks);
    }
}
