package com.rag.app.service;

import com.rag.app.dto.ChatDTOs.*;
import com.rag.app.exceptions.BadRequestException;
import com.rag.app.exceptions.ResourceNotFoundException;
import com.rag.app.model.ChatHistory;
import com.rag.app.model.ChatSession;
import com.rag.app.model.RagModels.AnswerResponse;
import com.rag.app.model.User;
import com.rag.app.repository.ChatHistoryRepository;
import com.rag.app.repository.ChatSessionRepository;
import com.rag.app.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Service
@RequiredArgsConstructor
public class ChatHistoryService {

    private static final long STREAM_TIMEOUT_MS = 120_000L;

    private final ChatHistoryRepository  historyRepository;
    private final ChatSessionRepository  sessionRepository;
    private final UserRepository         userRepository;
    private final RagQueryService        ragQueryService;

    // ── Session management ────────────────────────────────────────────────────

    /** List all sessions for a user (sidebar). */
    @Transactional(readOnly = true)
    public List<SessionSummaryDTO> getUserSessions(String email) {
        User user = getUser(email);
        return sessionRepository.findByUserIdOrderByUpdatedAtDesc(user.getId())
                .stream()
                .map(s -> new SessionSummaryDTO(s.getId(), s.getTitle(), s.getCreatedAt(), s.getUpdatedAt()))
                .toList();
    }

    /** Get full session detail (with all messages). */
    @Transactional(readOnly = true)
    public SessionDetailDTO getSession(String email, Long sessionId) {
        User        user    = getUser(email);
        ChatSession session = getOwnedSession(sessionId, user.getId());
        return toSessionDetail(session);
    }

    /** Create a new empty session (optional explicit creation). */
    @Transactional
    public SessionSummaryDTO createSession(String email, CreateSessionRequest req) {
        User        user    = getUser(email);
        String      title   = (req.title() != null && !req.title().isBlank()) ? req.title() : "New Chat";
        ChatSession session = ChatSession.builder().user(user).title(title).build();
        session = sessionRepository.save(session);
        return new SessionSummaryDTO(session.getId(), session.getTitle(), session.getCreatedAt(), session.getUpdatedAt());
    }

    /** Rename a session. */
    @Transactional
    public SessionSummaryDTO renameSession(String email, Long sessionId, RenameSessionRequest req) {
        User        user    = getUser(email);
        ChatSession session = getOwnedSession(sessionId, user.getId());
        if (req.title() == null || req.title().isBlank()) throw new BadRequestException("Title must not be blank");
        session.setTitle(req.title());
        session = sessionRepository.save(session);
        return new SessionSummaryDTO(session.getId(), session.getTitle(), session.getCreatedAt(), session.getUpdatedAt());
    }

    /** Delete a session and all its messages. */
    @Transactional
    public void deleteSession(String email, Long sessionId) {
        User user = getUser(email);
        getOwnedSession(sessionId, user.getId()); // ownership check
        sessionRepository.deleteById(sessionId);
        log.info("Deleted session {} for user {}", sessionId, email);
    }

    // ── Query + History persistence ───────────────────────────────────────────

    /**
     * Main entry point: run a RAG query and persist the result to chat history.
     * If sessionId is null, a new session is auto-created with the question as the title.
     */
    @Transactional
    public ChatQueryResponse query(String email, ChatQueryRequest req) {
        if (req.question() == null || req.question().isBlank()) {
            throw new BadRequestException("Question must not be blank");
        }

        User user = getUser(email);

        // Resolve or create session
        ChatSession session;
        if (req.sessionId() != null) {
            session = getOwnedSession(req.sessionId(), user.getId());
        } else {
            // Auto-create session; title = first ~60 chars of the question
            String autoTitle = req.question().length() > 60
                    ? req.question().substring(0, 60) + "…"
                    : req.question();
            session = ChatSession.builder().user(user).title(autoTitle).build();
            session = sessionRepository.save(session);
        }

        // Run the RAG pipeline
        AnswerResponse ragResponse = ragQueryService.query(req.question());

        // Persist Q&A to history
        ChatHistory entry = ChatHistory.builder()
                .user(user)
                .session(session)
                .question(req.question())
                .answer(ragResponse.answer())
                .foundInContext(ragResponse.foundInContext())
                .build();
        entry = historyRepository.save(entry);

        // Bump session updatedAt so it floats to top of sidebar
        sessionRepository.save(session);

        log.info("Saved chat history entry {} for user {} in session {}", entry.getId(), email, session.getId());

        ChatMessageDTO message = toMessageDTO(entry);
        return new ChatQueryResponse(session.getId(), session.getTitle(), message);
    }

    public SseEmitter queryStream(String email, ChatQueryRequest req) {
        if (req.question() == null || req.question().isBlank()) {
            throw new BadRequestException("Question must not be blank");
        }

        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        AtomicBoolean streamOpen = new AtomicBoolean(true);
        emitter.onCompletion(() -> streamOpen.set(false));
        emitter.onTimeout(() -> {
            if (streamOpen.compareAndSet(true, false)) {
                log.warn("Streaming query timed out for user {}", email);
                sendRawEvent(emitter, "error", "The answer is taking too long. Please try a shorter question or try again.");
                emitter.complete();
            }
        });
        emitter.onError(error -> {
            if (streamOpen.compareAndSet(true, false)) {
                log.warn("Streaming connection failed for user {}: {}", email, error.getMessage());
            }
        });
        User user = getUser(email);

        ChatSession session;
        if (req.sessionId() != null) {
            session = getOwnedSession(req.sessionId(), user.getId());
        } else {
            String autoTitle = req.question().length() > 60
                    ? req.question().substring(0, 60) + "…"
                    : req.question();
            session = ChatSession.builder().user(user).title(autoTitle).build();
            session = sessionRepository.save(session);
        }

        ChatSession finalSession = session;
        sendEvent(emitter, streamOpen, "meta", Map.of(
                "sessionId", finalSession.getId(),
                "sessionTitle", finalSession.getTitle()));

        StringBuilder streamedAnswer = new StringBuilder();
        ragQueryService.streamQuery(
                req.question(),
                token -> {
                    if (!streamOpen.get()) return;
                    streamedAnswer.append(token);
                    sendEvent(emitter, streamOpen, "token", token);
                },
                ragResponse -> {
                    if (!streamOpen.get()) return;
                    ChatHistory entry = ChatHistory.builder()
                            .user(user)
                            .session(finalSession)
                            .question(req.question())
                            .answer(ragResponse.answer())
                            .foundInContext(ragResponse.foundInContext())
                            .build();
                    entry = historyRepository.save(entry);
                    sessionRepository.save(finalSession);

                    ChatMessageDTO message = toMessageDTO(entry);
                    if (sendEvent(emitter, streamOpen, "done", new ChatQueryResponse(
                            finalSession.getId(), finalSession.getTitle(), message))) {
                        streamOpen.set(false);
                        emitter.complete();
                    }
                    log.info("Streamed and saved chat history entry {} for user {} in session {}",
                            entry.getId(), email, finalSession.getId());
                },
                error -> {
                    if (!streamOpen.compareAndSet(true, false)) return;
                    if (isOllamaUnavailable(error)) {
                        log.warn("Streaming query cannot continue for user {} because Ollama is unavailable", email);
                        sendRawEvent(emitter, "error",
                                "Ollama is not running. Please start Ollama and try again.");
                    } else {
                        log.error("Streaming query failed for user {}", email, error);
                        sendRawEvent(emitter, "error", "Sorry, I encountered an error. Please try again.");
                    }
                    emitter.complete();
                });

        return emitter;
    }

    private boolean isOllamaUnavailable(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String text = String.valueOf(current.getMessage()).toLowerCase();
            if (text.contains("connection refused") || text.contains("localhost:11434")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean sendEvent(SseEmitter emitter, AtomicBoolean streamOpen, String eventName, Object data) {
        if (!streamOpen.get()) return false;
        try {
            emitter.send(SseEmitter.event().name(eventName).data(data));
            return true;
        } catch (Exception e) {
            if (streamOpen.compareAndSet(true, false)) {
                log.warn("SSE connection closed while sending '{}': {}", eventName, e.getMessage());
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

    // ── Mappers ───────────────────────────────────────────────────────────────

    private SessionDetailDTO toSessionDetail(ChatSession session) {
        List<ChatMessageDTO> messages = historyRepository
                .findBySessionIdOrderByCreatedAtAsc(session.getId())
                .stream()
                .map(this::toMessageDTO)
                .toList();
        return new SessionDetailDTO(
                session.getId(), session.getTitle(),
                session.getCreatedAt(), session.getUpdatedAt(),
                messages
        );
    }

    private ChatMessageDTO toMessageDTO(ChatHistory h) {
        return new ChatMessageDTO(h.getId(), h.getQuestion(), h.getAnswer(), h.isFoundInContext(), h.getCreatedAt());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private User getUser(String email) {
        return userRepository.findByEmail(email)
                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + email));
    }

    private ChatSession getOwnedSession(Long sessionId, Long userId) {
        return sessionRepository.findByIdAndUserId(sessionId, userId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Session not found or does not belong to you: " + sessionId));
    }
}
