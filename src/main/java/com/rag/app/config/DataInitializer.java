package com.rag.app.config;

import com.rag.app.model.Role;
import com.rag.app.model.User;
import com.rag.app.model.enums.AuthProvider;
import com.rag.app.repository.RoleRepository;
import com.rag.app.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;

/**
 * Runs once at startup.
 *
 * What it does:
 *   1. Creates the ADMIN and USER roles if they don't exist.
 *   2. Creates a fixed admin user (credentials from env vars) if no admin exists yet.
 *
 * This is idempotent — safe to run on every restart.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DataInitializer implements ApplicationRunner {

    private final RoleRepository  roleRepository;
    private final UserRepository  userRepository;
    private final PasswordEncoder passwordEncoder;

    // ── Admin seed credentials — set these via environment variables ──────────
    // Defaults are only for local dev. Override in production via env vars.
    @Value("${app.admin.name:Admin}")
    private String adminName;

    @Value("${app.admin.email:admin@rag.com}")
    private String adminEmail;

    @Value("${app.admin.password:Admin@1234}")
    private String adminPassword;

    public static final String ROLE_ADMIN = "ADMIN";
    public static final String ROLE_USER  = "USER";

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        Role adminRole = seedRole(ROLE_ADMIN);
        Role userRole  = seedRole(ROLE_USER);
        seedAdminUser(adminRole, userRole);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Role seedRole(String roleName) {
        return roleRepository.findByName(roleName).orElseGet(() -> {
            Role role = Role.builder().name(roleName).build();
            roleRepository.save(role);
            log.info("Created role: {}", roleName);
            return role;
        });
    }

    private void seedAdminUser(Role adminRole, Role userRole) {
        if (userRepository.existsByEmail(adminEmail)) {
            log.info("Admin user already exists — skipping seed.");
            return;
        }

        User admin = User.builder()
                .name(adminName)
                .email(adminEmail)
                .password(passwordEncoder.encode(adminPassword))
                .enable(true)
                .provider(AuthProvider.LOCAL)
                .roles(Set.of(adminRole, userRole))  // admin also gets USER role
                .build();

        userRepository.save(admin);
        log.info("Admin user created with email: {}", adminEmail);
    }
}