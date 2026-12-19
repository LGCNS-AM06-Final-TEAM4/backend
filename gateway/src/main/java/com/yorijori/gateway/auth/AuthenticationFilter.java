package com.yorijori.gateway.auth;

import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import java.util.Optional;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * access token은 Gateway에서만 검증합니다. 검증한 sub(사용자 ID)를 헤더로 넘기고,
 * 남의 데이터 접근(403)은 각 서비스가 이 값으로 확인합니다.
 */
@Component
class AuthenticationFilter implements GlobalFilter, Ordered {

    // TODO [미정] 헤더 이름은 제안값입니다. 바꾸면 모든 서비스가 함께 바꿔야 합니다.
    static final String USER_ID_HEADER = "X-User-Id";
    private static final String BEARER = "Bearer ";

    private final ReactiveJwtDecoder jwtDecoder;
    private final JsonMapper jsonMapper;

    AuthenticationFilter(ReactiveJwtDecoder jwtDecoder, JsonMapper jsonMapper) {
        this.jwtDecoder = jwtDecoder;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String authorization = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);

        if (PublicApis.issuesToken(request) || (authorization == null && PublicApis.allowsAnonymous(request))) {
            return chain.filter(withUserId(exchange, null));
        }
        // 토큰을 보냈는데 잘못됐으면 비로그인 허용 API라도 401입니다.
        return userId(authorization)
                .flatMap(userId -> userId
                        .map(id -> chain.filter(withUserId(exchange, id)))
                        .orElseGet(() -> unauthorized(exchange.getResponse())));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    /** 검증에 실패하면 빈 Optional입니다. 뒤쪽 서비스 호출에서 난 오류와 섞이지 않게 여기서만 잡습니다. */
    private Mono<Optional<String>> userId(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            return Mono.just(Optional.empty());
        }
        return jwtDecoder.decode(authorization.substring(BEARER.length()).trim())
                .map(jwt -> Optional.ofNullable(jwt.getSubject()).filter(StringUtils::hasText))
                .onErrorResume(JwtException.class, e -> Mono.just(Optional.empty()))
                .defaultIfEmpty(Optional.empty());
    }

    /** 외부에서 온 사용자 ID 헤더는 항상 지우고, 검증한 값이 있을 때만 다시 넣습니다. */
    private ServerWebExchange withUserId(ServerWebExchange exchange, String userId) {
        ServerHttpRequest request = exchange.getRequest().mutate().headers(headers -> {
            headers.remove(USER_ID_HEADER);
            if (userId != null) {
                headers.set(USER_ID_HEADER, userId);
            }
        }).build();
        return exchange.mutate().request(request).build();
    }

    private Mono<Void> unauthorized(ServerHttpResponse response) {
        byte[] body = jsonMapper.writeValueAsBytes(ApiResponse.error(CommonErrorCode.UNAUTHORIZED));
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }
}
