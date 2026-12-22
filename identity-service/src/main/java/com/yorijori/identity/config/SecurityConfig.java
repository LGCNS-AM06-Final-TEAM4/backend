package com.yorijori.identity.config;

import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import java.nio.charset.StandardCharsets;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import tools.jackson.databind.json.JsonMapper;

@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(InternalApiProperties.class)
public class SecurityConfig {

    /** 내부 API는 사용자 로그인 대신 내부 공유 키만 확인합니다. 아래 사용자용 설정보다 먼저 적용됩니다. */
    @Bean
    @Order(1)
    SecurityFilterChain internalSecurityFilterChain(HttpSecurity http, JsonMapper jsonMapper,
            InternalApiProperties properties) throws Exception {
        http
            .securityMatcher(ApiPaths.INTERNAL + "/**")
            .csrf(csrf -> csrf.disable())
            .httpBasic(b -> b.disable())
            .formLogin(f -> f.disable())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .exceptionHandling(e -> e.authenticationEntryPoint(unauthorized(jsonMapper)))
            .addFilterBefore(new InternalApiKeyFilter(properties.apiKey()), AnonymousAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth.anyRequest().authenticated());
        return http.build();
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, JsonMapper jsonMapper) throws Exception {
        http
            .csrf(csrf -> csrf.disable())
            .httpBasic(b -> b.disable())
            .formLogin(f -> f.disable())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .exceptionHandling(e -> e.authenticationEntryPoint(unauthorized(jsonMapper)))
            .addFilterBefore(new GatewayUserIdFilter(), AnonymousAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.POST, ApiPaths.AUTH + "/oauth/*/login", ApiPaths.AUTH + "/token/refresh").permitAll()
                .requestMatchers("/actuator/health", "/error").permitAll()
                // SWAGGER_ENABLED=true일 때만 열리는 문서 경로. 꺼져 있으면 404입니다.
                .requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs", "/v3/api-docs.yaml", "/v3/api-docs/**").permitAll()
                .anyRequest().authenticated());
        return http.build();
    }

    private AuthenticationEntryPoint unauthorized(JsonMapper jsonMapper) {
        return (request, response, exception) -> {
            response.setStatus(CommonErrorCode.UNAUTHORIZED.status());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            jsonMapper.writeValue(response.getWriter(), ApiResponse.error(CommonErrorCode.UNAUTHORIZED));
        };
    }
}
