package com.rag.app.model;

import jakarta.validation.constraints.NotBlank;

import java.util.List;

public class RagModels {

    // ── Requests ──────────────────────────────────────────────────────────────

    public record QuestionRequest(
            @NotBlank(message = "Question must not be blank")
            String question
    ) {}

    // ── Responses ─────────────────────────────────────────────────────────────

    public record AnswerResponse(
            String answer,
            boolean foundInContext,
            List<SourceReference> sources
    ) {}

    public record SourceReference(
            String fileName,
            int    pageNumber,
            double similarityScore
    ) {}

    public record UploadResponse(
            String  message,
            String  fileName,
            int     chunksStored,
            boolean success
    ) {}

    public record DocumentListResponse(
            List<String> documents,
            int          totalDocuments,
            long         totalChunks
    ) {}

    public record DeleteResponse(
            String  message,
            int     chunksDeleted,
            boolean success
    ) {}

    public record ErrorResponse(
            String error,
            String details,
            int    status
    ) {}

    public record OllamaStatusResponse(
            boolean chatModelReachable,
            boolean embedModelReachable,
            String  chatModel,
            String  embedModel,
            String  ollamaUrl
    ) {}
}
