package com.rag.app.mapper;

import com.rag.app.dto.UserDTO;
import com.rag.app.model.User;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.stream.Collectors;

@Component
public class UserMapper {

    public User toEntity(UserDTO userDTO) {
        if (userDTO == null) return null;

        return User.builder()
                .id(userDTO.getId())
                .name(userDTO.getName())
                .email(userDTO.getEmail())
                .password(userDTO.getPassword())
                .enable(userDTO.isEnable())
                .createdAt(userDTO.getCreatedAt())
                .updatedAt(userDTO.getUpdatedAt())
                .provider(userDTO.getProvider())
                // FIX: was calling .stream() directly on getRoles() without null check — NPE for OAuth2 users
                .roles(userDTO.getRoles() == null ? Set.of() :
                        userDTO.getRoles().stream()
                                .map(RoleMapper::toEntity)
                                .collect(Collectors.toSet()))
                .build();
    }

    public UserDTO toDTO(User user) {
        if (user == null) return null;

        return UserDTO.builder()
                .id(user.getId())
                .name(user.getName())
                .email(user.getEmail())
                // password intentionally included here — callers that return
                // this to the client should use UserResponse (without password) instead
                .enable(user.isEnable())
                .createdAt(user.getCreatedAt())
                .updatedAt(user.getUpdatedAt())
                .provider(user.getProvider())
                // FIX: same null-safe guard on the entity side
                .roles(user.getRoles() == null ? Set.of() :
                        user.getRoles().stream()
                                .map(RoleMapper::toDTO)
                                .collect(Collectors.toSet()))
                .build();
    }
}