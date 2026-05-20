package com.rag.app.repository;

import com.rag.app.model.ChatHistory;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ChatHistoryRepository extends JpaRepository<ChatHistory, Long> {

    /** All messages in a session, oldest first (chat order). */
    List<ChatHistory> findBySessionIdOrderByCreatedAtAsc(Long sessionId);

    /** All messages for a user across ALL sessions (full history view). */
    List<ChatHistory> findByUserIdOrderByCreatedAtDesc(Long userId);

    /** Delete all history for a specific session (used when session is deleted). */
    void deleteBySessionId(Long sessionId);
}