package com.rag.app.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.app.model.RagModels.OllamaStatusResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Slf4j
@Service
public class OllamaHealthService {

    @Value("${spring.ai.ollama.base-url:http://localhost:11434}")
    private String ollamaBaseUrl;

    @Value("${spring.ai.ollama.chat.options.model:mistral}")
    private String chatModelName;

    @Value("${spring.ai.ollama.embedding.options.model:mxbai-embed-large}")
    private String embedModelName;

    private final OllamaChatModel ollamaChatModel;
    private final EmbeddingModel  embeddingModel;
    private final ObjectMapper    objectMapper = new ObjectMapper();

    public OllamaHealthService(OllamaChatModel ollamaChatModel,
                               EmbeddingModel  embeddingModel) {
        this.ollamaChatModel = ollamaChatModel;
        this.embeddingModel  = embeddingModel;
    }

    // ── Public API ─────────────────────────────────────────────────────────────

    /**
     * Calls Ollama's {@code /api/tags} endpoint and verifies that both the
     * chat and embedding models are present in the response.
     *
     * <p>Uses exact model-name matching against the {@code name} field of each
     * model entry to prevent false positives from substring matches
     * (e.g., "phi" matching "phi3").
     */
    public OllamaStatusResponse checkStatus() {
        boolean chatOk  = false;
        boolean embedOk = false;

        try {
            String tagsJson = RestClient.create()
                    .get()
                    .uri(ollamaBaseUrl + "/api/tags")
                    .retrieve()
                    .body(String.class);

            if (tagsJson != null && !tagsJson.isBlank()) {
                JsonNode root   = objectMapper.readTree(tagsJson);
                JsonNode models = root.path("models"); // array of { "name": "phi3:latest", ... }

                String chatBase  = baseName(chatModelName);
                String embedBase = baseName(embedModelName);

                if (models.isArray()) {
                    for (JsonNode model : models) {
                        String name = model.path("name").asText("");
                        // Match on the base name so "phi3" matches "phi3:latest"
                        // but NOT "phi3mini" (requires colon or end-of-string after base).
                        if (nameMatches(name, chatBase))  chatOk  = true;
                        if (nameMatches(name, embedBase)) embedOk = true;
                    }
                }
            }
        } catch (RestClientException e) {
            log.warn("Ollama unreachable during health check: {}", e.getMessage());
        } catch (Exception e) {
            log.error("Unexpected error during Ollama health check", e);
        }

        return new OllamaStatusResponse(
                chatOk, embedOk,
                chatModelName, embedModelName,
                ollamaBaseUrl
        );
    }

    /**
     * Quick liveness check — just hits the Ollama root URL.
     * Does not verify specific models.
     */
    public boolean isOllamaReachable() {
        try {
            RestClient.create()
                    .get()
                    .uri(ollamaBaseUrl)
                    .retrieve()
                    .toBodilessEntity();
            return true;
        } catch (Exception e) {
            log.debug("Ollama liveness check failed: {}", e.getMessage());
            return false;
        }
    }

    // ── Private helpers ────────────────────────────────────────────────────────

    /**
     * Strips the tag suffix from a model name.
     * e.g. {@code "phi3:latest"} → {@code "phi3"},
     *      {@code "phi3"}         → {@code "phi3"}.
     */
    private String baseName(String modelName) {
        if (modelName == null) return "";
        int colon = modelName.indexOf(':');
        return colon >= 0 ? modelName.substring(0, colon) : modelName;
    }

    /**
     * Returns {@code true} when {@code candidate} (a name returned by Ollama,
     * possibly including a tag like {@code "phi3:latest"}) refers to the same
     * base model as {@code base}.
     *
     * <p>Matches:  {@code "phi3"} == {@code "phi3:latest"} == {@code "phi3:q4"}
     * <p>No match: {@code "phi3"} ≠ {@code "phi3mini"} ≠ {@code "phi3mini:latest"}
     */
    private boolean nameMatches(String candidate, String base) {
        if (candidate == null || base == null) return false;
        String candidateBase = baseName(candidate);
        return candidateBase.equalsIgnoreCase(base);
    }
}