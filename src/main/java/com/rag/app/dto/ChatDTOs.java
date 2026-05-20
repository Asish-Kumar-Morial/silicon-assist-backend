package com.rag.app.dto;

import java.time.Instant;
import java.util.List;

/**
 * All DTOs for the Chat History & Session feature.
 */
public class ChatDTOs {

    // ── Requests ──────────────────────────────────────────────────────────────

    /** Used when creating a new chat session explicitly. */
    public record CreateSessionRequest(String title) {}

    /** Used when renaming a session. */
    public record RenameSessionRequest(String title) {}

    /** Question sent within an existing or new session. */
    public record ChatQueryRequest(
            Long   sessionId,   // null = auto-create a new session
            String question
    ) {}

    // ── Responses ─────────────────────────────────────────────────────────────

    public record SessionSummaryDTO(
            Long    id,
            String  title,
            Instant createdAt,
            Instant updatedAt
    ) {}

    public record ChatMessageDTO(
            Long    id,
            String  question,
            String  answer,
            boolean foundInContext,
            Instant createdAt
    ) {}

    public record SessionDetailDTO(
            Long                  id,
            String                title,
            Instant               createdAt,
            Instant               updatedAt,
            List<ChatMessageDTO>  messages
    ) {}

    /** Returned after a query — includes the new message + sessionId. */
    public record ChatQueryResponse(
            Long           sessionId,
            String         sessionTitle,
            ChatMessageDTO message
    ) {}
}