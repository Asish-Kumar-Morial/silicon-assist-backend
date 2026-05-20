package com.rag.app.controller;

import com.rag.app.dto.ChatDTOs.*;
import com.rag.app.service.ChatHistoryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

/**
 * Chat endpoints — all require a valid JWT Bearer token.
 *
 * The principal stored by JwtAuthenticationFilter is user.getEmail() (a String),
 * so we use @AuthenticationPrincipal String email — NOT UserDetails.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/chat")
@RequiredArgsConstructor
public class ChatController {

    private final ChatHistoryService chatHistoryService;

    // ── Sessions ──────────────────────────────────────────────────────────────

    @GetMapping("/sessions")
    public ResponseEntity<List<SessionSummaryDTO>> getSessions(
            @AuthenticationPrincipal String email) {
        return ResponseEntity.ok(chatHistoryService.getUserSessions(email));
    }

    @PostMapping("/sessions")
    public ResponseEntity<SessionSummaryDTO> createSession(
            @AuthenticationPrincipal String email,
            @RequestBody(required = false) CreateSessionRequest req) {
        if (req == null) req = new CreateSessionRequest(null);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(chatHistoryService.createSession(email, req));
    }

    @GetMapping("/sessions/{sessionId}")
    public ResponseEntity<SessionDetailDTO> getSession(
            @AuthenticationPrincipal String email,
            @PathVariable Long sessionId) {
        return ResponseEntity.ok(chatHistoryService.getSession(email, sessionId));
    }

    @PutMapping("/sessions/{sessionId}/rename")
    public ResponseEntity<SessionSummaryDTO> renameSession(
            @AuthenticationPrincipal String email,
            @PathVariable Long sessionId,
            @RequestBody RenameSessionRequest req) {
        return ResponseEntity.ok(chatHistoryService.renameSession(email, sessionId, req));
    }

    @DeleteMapping("/sessions/{sessionId}")
    public ResponseEntity<Void> deleteSession(
            @AuthenticationPrincipal String email,
            @PathVariable Long sessionId) {
        chatHistoryService.deleteSession(email, sessionId);
        return ResponseEntity.noContent().build();
    }

    // ── Query ─────────────────────────────────────────────────────────────────

    @PostMapping("/query")
    public ResponseEntity<ChatQueryResponse> query(
            @AuthenticationPrincipal String email,
            @RequestBody ChatQueryRequest req) {
        return ResponseEntity.ok(chatHistoryService.query(email, req));
    }

    @PostMapping(value = "/query/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter queryStream(
            @AuthenticationPrincipal String email,
            @RequestBody ChatQueryRequest req) {
        return chatHistoryService.queryStream(email, req);
    }
}
