package com.rag.app.mapper;

import com.rag.app.dto.RoleDTO;
import com.rag.app.model.Role;

public class RoleMapper {

    public static RoleDTO toDTO (Role role) {

        if (role == null) return null;

        return RoleDTO.builder()
                .id(role.getId())
                .name(role.getName())
                .build();
    }

    public static Role toEntity (RoleDTO roleDTO) {

        if (roleDTO == null) return null;

        return Role.builder()
                .id(roleDTO.getId())
                .name(roleDTO.getName())
                .build();
    }
}
