package com.rag.app.security;

import com.rag.app.repository.UserRepository;
import io.jsonwebtoken.*;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtService jwtService;

    private final UserRepository userRepository;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri.startsWith("/api/v1/auth/")
                || uri.startsWith("/api/v1/rag/public/")
                || uri.startsWith("/oauth2/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        String header = request.getHeader("Authorization");

        // FIX: previously the method returned without calling filterChain.doFilter()
        // when the header was absent — requests with no token were silently dropped.
        // Now we always call filterChain.doFilter() at the end regardless of outcome.
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7).trim();

            try {
                if (!jwtService.isAccessToken(token)) {
                    // Reject refresh tokens being used as access tokens
                    request.setAttribute("error", "Invalid Token Type");
                    filterChain.doFilter(request, response);
                    return;
                }

                Jws<Claims> jws     = jwtService.parse(token);
                Claims      payload = jws.getPayload();
                Long        userId  = Long.parseLong(payload.getSubject());

                // Only set authentication if not already set (avoids overwriting earlier filters)
                if (SecurityContextHolder.getContext().getAuthentication() == null) {
                    userRepository.findById(userId).ifPresent(user -> {
                        if (user.isEnable()) {
                            List<GrantedAuthority> authorities = user.getRoles() == null
                                    ? List.of()
                                    : user.getRoles().stream()
                                    .map(role -> new SimpleGrantedAuthority(role.getName()))
                                    .collect(Collectors.toList());

                            UsernamePasswordAuthenticationToken auth =
                                    new UsernamePasswordAuthenticationToken(
                                            user.getEmail(), null, authorities);
                            auth.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                            SecurityContextHolder.getContext().setAuthentication(auth);
                        }
                    });
                }

            } catch (ExpiredJwtException e) {
                log.debug("JWT expired: {}", e.getMessage());
                request.setAttribute("error", "Token Expired");
            } catch (MalformedJwtException | UnsupportedJwtException e) {
                log.debug("Malformed JWT: {}", e.getMessage());
                request.setAttribute("error", "Invalid Token");
            } catch (JwtException e) {
                log.debug("JWT error: {}", e.getMessage());
                request.setAttribute("error", "Invalid Token");
            } catch (Exception e) {
                log.warn("Unexpected error parsing JWT: {}", e.getMessage());
                request.setAttribute("error", "Invalid Token");
            }
        }

        // FIX: always continue the filter chain — previously missing when header was null
        filterChain.doFilter(request, response);
    }
}
