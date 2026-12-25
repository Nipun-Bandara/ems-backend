package com.ems.document_service;

import com.ems.common.error.ErrorResponseWriter;
import com.ems.common.security.GatewayAuthenticationFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Only {@code /api/documents/**} and the health probe are served. Admin paths are limited by role
 * here and again per method; every other path is denied.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {
    private final ObjectMapper objectMapper;

    public SecurityConfig(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http.cors(AbstractHttpConfigurer::disable)
                .csrf(AbstractHttpConfigurer::disable)
                .exceptionHandling(
                        ex -> ex.authenticationEntryPoint((request, response, e) -> ErrorResponseWriter.write(
                                        objectMapper,
                                        request,
                                        response,
                                        HttpStatus.UNAUTHORIZED,
                                        "Unauthorized",
                                        "Authentication is required to access this resource"))
                                .accessDeniedHandler((request, response, e) -> ErrorResponseWriter.write(
                                        objectMapper,
                                        request,
                                        response,
                                        HttpStatus.FORBIDDEN,
                                        "Forbidden",
                                        "You do not have permission to access this resource")))
                .authorizeHttpRequests(auth -> auth.requestMatchers("/actuator/health", "/actuator/health/**")
                        .permitAll()
                        .requestMatchers("/api/documents/admin/employees/*", "/api/documents/admin/reviewers/*")
                        .hasRole("SYSTEM_ADMIN")
                        .requestMatchers("/api/documents/letters/review/**", "/api/documents/letters/review")
                        .hasAnyRole("HR_MANAGER", "SYSTEM_ADMIN")
                        .requestMatchers("/api/documents/letters/templates/**", "/api/documents/letters/templates")
                        .hasAnyRole("HR_MANAGER", "SYSTEM_ADMIN")
                        .requestMatchers("/api/documents/admin/**")
                        .hasAnyRole("HR_MANAGER", "SYSTEM_ADMIN")
                        .requestMatchers("/api/documents/**")
                        .authenticated()
                        .anyRequest()
                        .denyAll())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new GatewayAuthenticationFilter(), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
