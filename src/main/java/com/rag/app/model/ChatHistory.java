package com.rag.app.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * Stores a single Q&A exchange within a ChatSession.
 * Links to both the User (for fast per-user queries) and the ChatSession
 * (for per-chat queries).
 */
@Entity
@Table(name = "chat_history", indexes = {
        @Index(name = "idx_chat_history_user_id",    columnList = "user_id"),
        @Index(name = "idx_chat_history_session_id", columnList = "session_id")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ChatHistory {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Direct link to user — allows fast "all history for user" queries. */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    /** The session this message belongs to. */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "session_id", nullable = false)
    private ChatSession session;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String question;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String answer;

    /** True if the RAG pipeline found an answer in context; false = "not found" fallback. */
    @Builder.Default
    @Column(nullable = false)
    private boolean foundInContext = false;

    @Builder.Default
    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) createdAt = Instant.now();
    }
}