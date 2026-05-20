package com.rag.app.controller;

import com.rag.app.model.RagModels.*;
import com.rag.app.service.DocumentManagementService;
import com.rag.app.service.OllamaHealthService;
import com.rag.app.service.PdfIngestionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/v1/rag/admin")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('ADMIN')")   // class-level guard — applies to all endpoints below
public class AdminRagController {

    private final PdfIngestionService       ingestionService;
    private final DocumentManagementService docService;
    private final OllamaHealthService       ollamaHealthService;

    // ── 1. Upload PDF ─────────────────────────────────────────────────────────
    /**
     * POST /api/rag/admin/upload
     */
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<UploadResponse> upload(
            @RequestParam("file") MultipartFile file) {

        if (file.isEmpty()) {
            return ResponseEntity.badRequest()
                    .body(new UploadResponse("File is empty", null, 0, false));
        }

        String ct = file.getContentType();
        if (ct == null || !ct.equalsIgnoreCase("application/pdf")) {
            return ResponseEntity.badRequest()
                    .body(new UploadResponse("Only PDF files are accepted",
                            file.getOriginalFilename(), 0, false));
        }

        try {
            UploadResponse resp = ingestionService.ingestPdf(file);
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("Upload failed for {}: {}", file.getOriginalFilename(), e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new UploadResponse("Ingestion failed: " + e.getMessage(),
                            file.getOriginalFilename(), 0, false));
        }
    }

    // ── 2. List Documents ─────────────────────────────────────────────────────
    /**
     * GET /api/rag/admin/documents
     */
    @GetMapping("/documents")
    public ResponseEntity<DocumentListResponse> listDocuments() {
        List<String> docs  = docService.listDocuments();
        long         total = docService.totalChunks();
        return ResponseEntity.ok(new DocumentListResponse(docs, docs.size(), total));
    }

    // ── 3. Delete Document ────────────────────────────────────────────────────
    /**
     * DELETE /api/rag/admin/documents/{fileName}
     */
    @DeleteMapping("/documents/{fileName}")
    public ResponseEntity<DeleteResponse> deleteDocument(
            @PathVariable String fileName) {
        try {
            int deleted = docService.deleteDocument(fileName);
            if (deleted == 0) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(new DeleteResponse("Document not found: " + fileName, 0, false));
            }
            return ResponseEntity.ok(
                    new DeleteResponse("Deleted successfully", deleted, true));
        } catch (Exception e) {
            log.error("Delete failed for {}: {}", fileName, e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new DeleteResponse("Delete failed: " + e.getMessage(), 0, false));
        }
    }

    // ── 4. Ollama Status ──────────────────────────────────────────────────────
    /**
     * GET /api/rag/admin/ollama/status
     */
    @GetMapping("/ollama/status")
    public ResponseEntity<OllamaStatusResponse> ollamaStatus() {
        return ResponseEntity.ok(ollamaHealthService.checkStatus());
    }
}