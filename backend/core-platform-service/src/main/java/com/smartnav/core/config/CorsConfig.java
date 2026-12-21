package com.smartnav.core.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Strict origin allowlist CORS policy (never wildcard '*').
 */
@Configuration
public class CorsConfig {

    private static final List<String> DEFAULT_ORIGIN_PATTERNS = List.of(
            "https://smartnav-eight.vercel.app",
            "https://smartnav-*.vercel.app",
            "https://argus-ai-*.vercel.app",
            "http://localhost:*",
            "http://127.0.0.1:*"
    );

    @Bean
    public CorsWebFilter corsWebFilter(AppProperties props) {
        CorsConfiguration config = new CorsConfiguration();
        List<String> patterns = new ArrayList<>(DEFAULT_ORIGIN_PATTERNS);
        if (props.cors() != null && props.cors().allowedOrigins() != null && !props.cors().allowedOrigins().isBlank()) {
            Arrays.stream(props.cors().allowedOrigins().split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty() && !"*".equals(s))
                    .forEach(patterns::add);
        }
        config.setAllowedOriginPatterns(patterns);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of(
                "Content-Type",
                "Authorization",
                "X-Device-Id",
                "X-Request-Id",
                "Idempotency-Key",
                "traceparent"
        ));
        config.setExposedHeaders(List.of("X-Request-Id", "Retry-After"));
        config.setAllowCredentials(false);
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return new CorsWebFilter(source);
    }
}
