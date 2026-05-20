package com.rag.app.dto;

import lombok.*;

import java.time.Instant;
import java.util.Set;

@Setter
@Getter
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class UserResponse {

    private Long id;

    private String name;

    private String email;

    private boolean enable;

    private Instant createdAt;

    private Set<String> roles;
}
