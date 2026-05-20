package com.rag.app.security;

import com.rag.app.config.DataInitializer;
import com.rag.app.mapper.UserMapper;
import com.rag.app.model.RefreshToken;
import com.rag.app.model.Role;
import com.rag.app.model.User;
import com.rag.app.model.enums.AuthProvider;
import com.rag.app.repository.RefreshTokenRepository;
import com.rag.app.repository.RoleRepository;
import com.rag.app.repository.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/**
 * After Google OAuth2 succeeds:
 *  1. Resolve (or create) the User record.
 *  2. Persist a RefreshToken and attach it as an HttpOnly cookie.
 *  3. Redirect the browser to the frontend /oauth2/callback page.
 *     The frontend calls POST /api/v1/auth/refresh (sends the cookie) to obtain
 *     the access token — no token is ever placed in the URL.
 *
 * Set FRONTEND_BASE_URL in application.properties / environment:
 *   app.frontend.base-url=http://localhost:5173
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OAuth2SuccessHandler implements AuthenticationSuccessHandler {

    private final JwtService             jwtService;
    private final CookieService          cookieService;
    private final UserMapper             userMapper;
    private final RefreshTokenRepository refreshTokenRepository;
    private final UserRepository         userRepository;
    private final RoleRepository         roleRepository;

    /** e.g. http://localhost:5173  (no trailing slash) */
    @Value("${app.frontend.base-url:http://10.176.133.151:3000}")
    private String frontendBaseUrl;

    @Override
    public void onAuthenticationSuccess(HttpServletRequest  request,
                                        HttpServletResponse response,
                                        Authentication      authentication) throws IOException {

        OAuth2User oAuth2User     = (OAuth2User) authentication.getPrincipal();
        String     registrationId = "unknown";

        if (authentication instanceof OAuth2AuthenticationToken token) {
            registrationId = token.getAuthorizedClientRegistrationId();
        }

        try {
            User user = resolveUser(oAuth2User, registrationId);

            // ── Persist refresh token ─────────────────────────────────────
            String       jti            = UUID.randomUUID().toString();
            RefreshToken refreshTokenOb = RefreshToken.builder()
                    .jti(jti)
                    .user(user)
                    .revoked(false)
                    .createdAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(jwtService.getRefreshTtlSeconds()))
                    .build();
            refreshTokenRepository.save(refreshTokenOb);

            String refreshToken = jwtService.generateRefreshToken(user, jti);

            // ── Attach HttpOnly refresh-token cookie ──────────────────────
            cookieService.attachRefreshCookie(response, refreshToken, (int) jwtService.getRefreshTtlSeconds());
            cookieService.addNoStoreHeaders(response);

            // ── Redirect to frontend callback (no token in URL) ───────────
            response.sendRedirect(frontendBaseUrl + "/oauth2/callback");

        } catch (Exception ex) {
            log.error("OAuth2 success handler error: {}", ex.getMessage(), ex);
            String msg = java.net.URLEncoder.encode(ex.getMessage(), java.nio.charset.StandardCharsets.UTF_8);
            response.sendRedirect(frontendBaseUrl + "/oauth2/callback?error=" + msg);
        }
    }

    // ─────────────────────────────────────────────────────────────────────────

    private User resolveUser(OAuth2User oAuth2User, String registrationId) {
        return switch (registrationId) {
            case "google" -> {
                String email = oAuth2User.getAttribute("email");
                String name  = oAuth2User.getAttribute("name");

                if (email == null || email.isBlank()) {
                    throw new IllegalStateException("Google did not return an email address.");
                }

                yield userRepository.findByEmail(email).orElseGet(() -> {
                    Role userRole = roleRepository.findByName(DataInitializer.ROLE_USER)
                            .orElseThrow(() -> new IllegalStateException(
                                    "USER role not found. Ensure DataInitializer has run."));

                    User newUser = User.builder()
                            .email(email)
                            .name(name != null ? name : email)
                            .provider(AuthProvider.GOOGLE)
                            .password(null)
                            .enable(true)
                            .roles(Set.of(userRole))
                            .build();

                    log.info("New OAuth2 user registered via Google: {}", email);
                    return userRepository.save(newUser);
                });
            }
            default -> throw new IllegalArgumentException(
                    "Unsupported OAuth2 provider: " + registrationId);
        };
    }
}