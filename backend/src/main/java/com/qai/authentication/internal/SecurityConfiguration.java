package com.qai.authentication.internal;

import jakarta.servlet.DispatcherType;
import com.qai.authentication.HttpSecurityProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Spring Security setup.
 * <ul>
 *   <li>{@code /internal/**}: service-to-service, authenticated by {@code InternalApiTokenFilter} (servlet filter
 *       ahead of this chain); no user authentication here.
 *   <li>everything else: stateless bearer-token resource server. Spring's CSRF protection is off because the
 *       access token is sent in a header, never a cookie; the two cookie-authenticated endpoints (refresh,
 *       logout) enforce a double-submit CSRF token themselves.
 * </ul>
 * Authorization of individual operations happens in the services/controllers through {@code ProjectAccess}; this
 * chain only decides which paths need an authenticated user at all.
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfiguration {

    static final String[] PUBLIC_API = {
        "/api/v1/auth/login",
        "/api/v1/auth/refresh",
        "/api/v1/auth/logout",
        "/api/v1/auth/activate",
        "/api/v1/auth/password-reset/request",
        "/api/v1/auth/password-reset/confirm",
        "/api/v1/system/info",
        "/api/v1/system/stream",
        // CI pipelines authenticate with X-Qai-Ci-Token, checked by the CI controller (never a bearer JWT).
        "/api/v1/ci/**",
    };

    @Bean
    PasswordEncoder passwordEncoder() {
        // Argon2id (Spring Security 5.8+ defaults: 16 MiB memory, 2 iterations); bcrypt accepted for future imports.
        PasswordEncoder argon2 =
            Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
        return new DelegatingPasswordEncoder(
            "argon2",
            Map.of("argon2", argon2, "bcrypt", new BCryptPasswordEncoder())
        );
    }

    /**
     * Prometheus scrape endpoint: only with {@code Authorization: Bearer <QAI_METRICS_TOKEN>} (compared in constant
     * time). Without a configured token every request is refused. Nginx never routes {@code /actuator/*} except health.
     */
    @Bean
    @Order(0)
    SecurityFilterChain metricsChain(
        HttpSecurity http,
        @Value("${qai.metrics.token:}") String token
    ) throws Exception {
        byte[] expected = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        return http
            .securityMatcher("/actuator/prometheus")
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(s ->
                s.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
            )
            .requestCache(AbstractHttpConfigurer::disable)
            .authorizeHttpRequests(a ->
                a.anyRequest().access((authentication, context) -> {
                    String header = context
                        .getRequest()
                        .getHeader("Authorization");
                    return new AuthorizationDecision(
                        !token.isBlank() &&
                            header != null &&
                            MessageDigest.isEqual(
                                header.getBytes(StandardCharsets.UTF_8),
                                expected
                            )
                    );
                })
            )
            .exceptionHandling(e ->
                e.authenticationEntryPoint(
                    new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)
                )
            )
            .build();
    }

    @Bean
    @Order(1)
    SecurityFilterChain internalChain(HttpSecurity http) throws Exception {
        return http
            .securityMatcher("/internal/**")
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(s ->
                s.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
            )
            .requestCache(AbstractHttpConfigurer::disable)
            .authorizeHttpRequests(a -> a.anyRequest().permitAll())
            .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain apiChain(
        HttpSecurity http,
        AccessTokenService accessTokens,
        SessionAuthenticationConverter converter,
        SecurityErrorWriter errors,
        RateLimiter rateLimiter,
        HttpSecurityProperties httpProperties
    ) throws Exception {
        return http
            .csrf(AbstractHttpConfigurer::disable)
            .cors(c -> c.configurationSource(corsSource(httpProperties)))
            .sessionManagement(s ->
                s.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
            )
            .requestCache(AbstractHttpConfigurer::disable)
            .formLogin(AbstractHttpConfigurer::disable)
            .httpBasic(AbstractHttpConfigurer::disable)
            .logout(AbstractHttpConfigurer::disable)
            .anonymous(a -> {})
            .headers(h ->
                h
                    .contentSecurityPolicy(csp ->
                        csp.policyDirectives(
                            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
                                "img-src 'self' data:; object-src 'none'; frame-ancestors 'none'; base-uri 'none'"
                        )
                    )
                    .frameOptions(f -> f.deny())
                    .referrerPolicy(r ->
                        r.policy(
                            ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER
                        )
                    )
                    .httpStrictTransportSecurity(hsts ->
                        hsts.includeSubDomains(true).maxAgeInSeconds(31_536_000)
                    )
            )
            .authorizeHttpRequests(a ->
                a
                    // Async dispatches (SSE completion) belong to a request that was already authorized.
                    .dispatcherTypeMatchers(DispatcherType.ASYNC)
                    .permitAll()
                    .requestMatchers(HttpMethod.OPTIONS, "/api/**")
                    .permitAll()
                    .requestMatchers(PUBLIC_API)
                    .permitAll()
                    .requestMatchers(
                        "/actuator/health",
                        "/actuator/health/**",
                        "/actuator/info"
                    )
                    .permitAll()
                    .requestMatchers(
                        "/v3/api-docs/**",
                        "/swagger-ui/**",
                        "/swagger-ui.html"
                    )
                    .permitAll()
                    .requestMatchers("/error")
                    .permitAll()
                    .requestMatchers("/api/**")
                    .authenticated()
                    .anyRequest()
                    .denyAll()
            )
            .oauth2ResourceServer(o ->
                o
                    .jwt(j ->
                        j
                            .decoder(accessTokens.decoder())
                            .jwtAuthenticationConverter(converter)
                    )
                    .authenticationEntryPoint(errors)
                    .accessDeniedHandler(errors)
            )
            .exceptionHandling(e ->
                e.authenticationEntryPoint(errors).accessDeniedHandler(errors)
            )
            .addFilterAfter(
                new ApiRateLimitFilter(rateLimiter, httpProperties, errors),
                BearerTokenAuthenticationFilter.class
            )
            .build();
    }

    static CorsConfigurationSource corsSource(
        HttpSecurityProperties properties
    ) {
        UrlBasedCorsConfigurationSource source =
            new UrlBasedCorsConfigurationSource();
        if (properties.allowedOrigins().isEmpty()) {
            return source; // same-origin only
        }
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(properties.allowedOrigins());
        cors.setAllowedMethods(
            List.of("GET", "POST", "PUT", "PATCH", "DELETE")
        );
        cors.setAllowedHeaders(
            List.of(
                "Authorization",
                "Content-Type",
                "X-CSRF-Token",
                "X-Correlation-Id"
            )
        );
        cors.setExposedHeaders(
            List.of("X-Correlation-Id", "Retry-After", "Location")
        );
        cors.setAllowCredentials(true);
        cors.setMaxAge(600L);
        source.registerCorsConfiguration("/api/**", cors);
        return source;
    }
}
