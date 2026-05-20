package com.rag.app.repository;

import com.rag.app.model.ChatSession;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ChatSessionRepository extends JpaRepository<ChatSession, Long> {

    /** All sessions for a user, newest first (sidebar list). */
    List<ChatSession> findByUserIdOrderByUpdatedAtDesc(Long userId);

    /** Verify ownership before any operation. */
    Optional<ChatSession> findByIdAndUserId(Long sessionId, Long userId);

    /** Count sessions per user. */
    long countByUserId(Long userId);
}