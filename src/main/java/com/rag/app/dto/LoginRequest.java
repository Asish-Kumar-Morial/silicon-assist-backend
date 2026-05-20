package com.rag.app.dto;

public record LoginRequest(
        String email,
        String password
) {
}
