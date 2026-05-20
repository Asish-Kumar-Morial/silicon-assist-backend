package com.rag.app.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.rag.app.model.enums.AuthProvider;
import lombok.*;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class UserDTO {

    private Long id;

    private String name;

    private String email;

    // FIX: password was being serialized into every API response (login, refresh, register).
    // WRITE_ONLY means Jackson accepts it on input (registration) but never includes it in output.
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String password;

    private boolean enable = true;

    private Instant createdAt = Instant.now();
    private Instant updatedAt = Instant.now();

    private AuthProvider provider = AuthProvider.LOCAL;

    private Set<RoleDTO> roles = new HashSet<>();
}