package com.rag.app.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.app.dto.ApiError;
import com.rag.app.security.JwtAuthenticationFilter;
import jakarta.servlet.DispatcherType;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity          // enables @PreAuthorize on AdminRagController
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter    jwtAuthenticationFilter;
    private final AuthenticationSuccessHandler authenticationSuccessHandler;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity httpSecurity) throws Exception {

        httpSecurity
                .csrf(csrf -> csrf.disable())
                .cors(Customizer.withDefaults())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth

                        // SSE uses servlet async dispatch after the response starts.
                        // Re-authorizing that dispatch can fail after the stream is committed.
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()

                        // ── Public auth endpoints ──────────────────────────
                        .requestMatchers("/api/v1/auth/register").permitAll()
                        .requestMatchers("/api/v1/auth/login").permitAll()
                        .requestMatchers("/api/v1/auth/refresh").permitAll()
                        .requestMatchers("/api/v1/auth/logout").permitAll()

                        // ── Public RAG endpoints (no login needed) ─────────
                        .requestMatchers("/api/v1/rag/public/**").permitAll()

                        // ── Admin RAG endpoints (ADMIN role required) ──────
                        .requestMatchers("/api/v1/rag/admin/**").hasAuthority("ADMIN")

                        // ── Everything else needs authentication ───────────
                        .anyRequest().authenticated()
                )
                .oauth2Login(oauth2 -> oauth2
                        .successHandler(authenticationSuccessHandler)
                        .failureHandler(null)
                )
                .logout(AbstractHttpConfigurer::disable)
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, e) -> {
                            if (response.isCommitted()) return;
                            response.setStatus(401);
                            response.setContentType("application/json");
                            String message = e.getMessage();
                            String error = (String) request.getAttribute("error");
                            if (error != null) message = error;

                            var apiError = ApiError.of(
                                    HttpStatus.UNAUTHORIZED.value(),
                                    "Unauthorized Access !!",
                                    message,
                                    request.getRequestURI(),
                                    true
                            );
                            new ObjectMapper().writeValue(response.getWriter(), apiError);
                        })
                        // 403 handler for authenticated users lacking ADMIN role
                        .accessDeniedHandler((request, response, e) -> {
                            if (response.isCommitted()) return;
                            response.setStatus(403);
                            response.setContentType("application/json");
                            var apiError = ApiError.of(
                                    HttpStatus.FORBIDDEN.value(),
                                    "Access Denied",
                                    "You do not have permission to access this resource.",
                                    request.getRequestURI(),
                                    false
                            );
                            new ObjectMapper().writeValue(response.getWriter(), apiError);
                        })
                )
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return httpSecurity.build();
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration configuration) throws Exception {
        return configuration.getAuthenticationManager();
    }
}
