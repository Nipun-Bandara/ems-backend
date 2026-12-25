package com.ems.engagement_service;

import com.ems.common.error.ErrorResponseWriter;
import com.ems.common.security.GatewayAuthenticationFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import tools.jackson.databind.ObjectMapper;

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
                .exceptionHandling(ex -> ex.authenticationEntryPoint(
                                (request, response, authException) -> ErrorResponseWriter.write(
                                        objectMapper,
                                        request,
                                        response,
                                        HttpStatus.UNAUTHORIZED,
                                        "Unauthorized",
                                        "Authentication is required to access this resource"))
                        .accessDeniedHandler((request, response, accessDeniedException) -> ErrorResponseWriter.write(
                                objectMapper,
                                request,
                                response,
                                HttpStatus.FORBIDDEN,
                                "Forbidden",
                                "You do not have permission to access this resource")))
                .authorizeHttpRequests(auth -> auth.requestMatchers("/actuator/health", "/actuator/health/**")
                        .permitAll()
                        .requestMatchers("/api/engagement/admin/**")
                        .hasAnyRole("HR_MANAGER", "SYSTEM_ADMIN")
                        // Each user answers for themselves; the only event write open to employees.
                        .requestMatchers(HttpMethod.POST, "/api/engagement/events/*/rsvp")
                        .authenticated()
                        .requestMatchers(HttpMethod.DELETE, "/api/engagement/events/*/rsvp")
                        .authenticated()
                        // Shared events are company-wide: only HR/admin write them. Refused before any
                        // handler or body parsing, so employees get 403 rather than 400 or 404.
                        .requestMatchers(HttpMethod.POST, "/api/engagement/events", "/api/engagement/events/**")
                        .hasAnyRole("HR_MANAGER", "SYSTEM_ADMIN")
                        .requestMatchers(HttpMethod.PUT, "/api/engagement/events/**")
                        .hasAnyRole("HR_MANAGER", "SYSTEM_ADMIN")
                        .requestMatchers(HttpMethod.PATCH, "/api/engagement/events/**")
                        .hasAnyRole("HR_MANAGER", "SYSTEM_ADMIN")
                        .requestMatchers(HttpMethod.DELETE, "/api/engagement/events/**")
                        .hasAnyRole("HR_MANAGER", "SYSTEM_ADMIN")
                        // Goals and todos (/api/engagement/me/**) belong to the caller; ownership is
                        // checked per row from the gateway identity, never from a path or body userId.
                        .anyRequest()
                        .authenticated())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new GatewayAuthenticationFilter(), UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }
}
