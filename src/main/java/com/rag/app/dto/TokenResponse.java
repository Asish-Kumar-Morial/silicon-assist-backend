package com.rag.app.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record TokenResponse(
        String  accessToken,

        // Refresh token travels via HttpOnly cookie — no reason to expose it in the JSON body.
        // WRITE_ONLY means it won't appear in serialized responses.
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        String  refreshToken,

        long    expiration,
        String  tokenType,
        UserDTO userDTO
) {
    public static TokenResponse of(String accessToken, String refreshToken,
                                   long expiration, UserDTO userDTO) {
        return new TokenResponse(accessToken, refreshToken, expiration, "Bearer", userDTO);
    }
}