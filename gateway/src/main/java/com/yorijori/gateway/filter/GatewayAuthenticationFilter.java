package com.yorijori.gateway.filter;

import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

@Component
public class GatewayAuthenticationFilter implements GlobalFilter, Ordered {

    // 임시 이름은 identity의 GatewayUserIdFilter와 맞춥니다.
    private static final String USER_ID_HEADER = "X-User-Id";
    private static final Pattern BEARER = Pattern.compile("Bearer ([A-Za-z0-9._-]+)", Pattern.CASE_INSENSITIVE);

    private final JwtDecoder jwtDecoder;
    private final byte[] unauthorizedBody;

    GatewayAuthenticationFilter(JwtDecoder jwtDecoder, JsonMapper jsonMapper) {
        this.jwtDecoder = jwtDecoder;
        this.unauthorizedBody = jsonMapper.writeValueAsBytes(ApiResponse.error(CommonErrorCode.UNAUTHORIZED));
    }

    @Override
    public int getOrder() {
        return -100;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        // 로그인과 재발급은 access token과 무관하게 처리하고 refresh 쿠키는 보존한다.
        if (PublicApiPaths.isAnonymousAuthPost(request)) {
            return forward(exchange, chain, null);
        }

        List<String> authorization = request.getHeaders().getOrEmpty(HttpHeaders.AUTHORIZATION);
        if (authorization.isEmpty()) {
            return PublicApiPaths.allowsAnonymous(request)
                    ? forward(exchange, chain, null) : unauthorized(exchange);
        }
        if (authorization.size() != 1) {
            return unauthorized(exchange);
        }

        Matcher bearer = BEARER.matcher(authorization.get(0));
        if (!bearer.matches()) {
            return unauthorized(exchange);
        }

        String userId;
        try {
            userId = jwtDecoder.decode(bearer.group(1)).getSubject();
        } catch (JwtException e) {
            return unauthorized(exchange);
        }
        return forward(exchange, chain, userId);
    }

    private Mono<Void> forward(ServerWebExchange exchange, GatewayFilterChain chain, String userId) {
        ServerHttpRequest request = exchange.getRequest().mutate().headers(headers -> {
            headers.remove(USER_ID_HEADER);
            headers.remove(HttpHeaders.AUTHORIZATION);
            if (userId != null) {
                headers.set(USER_ID_HEADER, userId);
            }
        }).build();
        return chain.filter(exchange.mutate().request(request).build());
    }

    private Mono<Void> unauthorized(ServerWebExchange exchange) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        return response.writeWith(Mono.just(response.bufferFactory().wrap(unauthorizedBody)));
    }
}
