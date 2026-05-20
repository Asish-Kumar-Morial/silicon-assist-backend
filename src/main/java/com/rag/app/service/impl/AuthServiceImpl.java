package com.rag.app.service.impl;

import com.rag.app.config.DataInitializer;
import com.rag.app.dto.RoleDTO;
import com.rag.app.dto.UserDTO;
import com.rag.app.model.Role;
import com.rag.app.repository.RoleRepository;
import com.rag.app.service.AuthService;
import com.rag.app.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.Set;

@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    private final UserService userService;

    private final PasswordEncoder passwordEncoder;

    private final RoleRepository roleRepository;

    @Override
    public UserDTO registerUser(UserDTO userDTO) {
        userDTO.setPassword(passwordEncoder.encode(userDTO.getPassword()));

        // Auto-assign USER role to every new registrant.
        // The role is guaranteed to exist because DataInitializer seeds it at startup.
        Role userRole = roleRepository.findByName(DataInitializer.ROLE_USER)
                .orElseThrow(() -> new IllegalStateException(
                        "USER role not found. Ensure DataInitializer has run."));

        RoleDTO roleDTO = RoleDTO.builder()
                .id(userRole.getId())
                .name(userRole.getName())
                .build();

        userDTO.setRoles(Set.of(roleDTO));

        return userService.createUser(userDTO);
    }
}
