package com.yorijori.gateway.error;

import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.exception.ErrorCode;
import com.yorijori.common.response.ApiResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.config.GlobalCorsProperties;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsProcessor;
import org.springframework.web.cors.reactive.DefaultCorsProcessor;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebExceptionHandler;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import reactor.netty.channel.AbortedException;
import tools.jackson.databind.json.JsonMapper;

/**
 * gateway가 직접 만드는 오류 응답을 공통 형식으로 바꾼다. 서비스가 보낸 오류 응답은 예외가 아니라서 여기로 오지 않는다.
 *
 * <ul>
 *   <li>서비스가 등록되지 않았거나 연결하지 못함, 응답 전에 연결이 끊김: 503 SERVICE_UNAVAILABLE</li>
 *   <li>이미 상태가 정해진 오류(없는 경로 404, 405 등): 상태를 유지하고 같은 상태의 공통 코드를 쓴다</li>
 *   <li>요청이 너무 큼(RequestSizeFilter): 413 PAYLOAD_TOO_LARGE</li>
 *   <li>공통 코드가 없는 상태(504 등): Spring 기본 응답을 그대로 둔다 (common의 CommonExceptionHandler와 같은 기준)</li>
 *   <li>그 밖의 예외: 500 INTERNAL_ERROR</li>
 * </ul>
 *
 * <p>예외 메시지에는 내부 주소나 요청 경로가 들어 있을 수 있어 응답에도 로그에도 넣지 않는다.
 *
 * <p>ErrorWebExceptionHandler로 만들면 Spring Boot 기본 처리기가 사라지므로 WebExceptionHandler로 두고 그보다 앞에서 처리한다.
 */
@Component
class GatewayErrorHandler implements WebExceptionHandler, Ordered {

    private static final Logger log = LoggerFactory.getLogger(GatewayErrorHandler.class);
    private static final int SPRING_BOOT_HANDLER_ORDER = -1;
    private static final int MAX_CAUSES = 5;
    private static final int MAX_FRAMES = 30;

    private final JsonMapper jsonMapper;
    private final UrlBasedCorsConfigurationSource corsConfigurations = new UrlBasedCorsConfigurationSource();
    private final CorsProcessor corsProcessor = new DefaultCorsProcessor();

    GatewayErrorHandler(JsonMapper jsonMapper, GlobalCorsProperties cors) {
        this.jsonMapper = jsonMapper;
        this.corsConfigurations.setCorsConfigurations(cors.getCorsConfigurations());
    }

    @Override
    public int getOrder() {
        return SPRING_BOOT_HANDLER_ORDER - 1;
    }

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable thrown) {
        Throwable error = Exceptions.unwrap(thrown);
        int status = statusOf(exchange, error);
        logServerError(exchange, error, status);

        if (exchange.getResponse().isCommitted()) {
            // 이미 나간 본문에 덧붙이지 않고 연결을 끊어, 받는 쪽이 끝까지 받은 것으로 알지 않게 한다
            return Mono.error(new ResponseAbortedException());
        }
        ErrorCode errorCode = errorCodeOf(status);
        return errorCode == null ? Mono.error(thrown) : write(exchange, errorCode, error);
    }

    private static int statusOf(ServerWebExchange exchange, Throwable error) {
        if (error instanceof ErrorResponse response) {
            return response.getStatusCode().value();
        }
        ResponseStatus declared = AnnotatedElementUtils.findMergedAnnotation(error.getClass(), ResponseStatus.class);
        if (declared != null) {
            return declared.code().value();
        }
        return isConnectionFailure(exchange, error) ? 503 : 500;
    }

    // 라우트를 탄 뒤의 입출력 오류는 서비스와의 연결 문제다: 연결 거부 · 시간 초과, 주소를 못 찾음, 응답 전에 끊김.
    // AbortedException은 요청을 보내는 도중에 서비스가 연결을 끊은 경우
    private static boolean isConnectionFailure(ServerWebExchange exchange, Throwable error) {
        return exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR) != null
                && (error instanceof IOException || error instanceof AbortedException);
    }

    // 409 · 422는 공통 코드의 뜻이 따로 정해져 있어(멱등 키 · 버전) 상태만 보고 고르지 않는다
    private static ErrorCode errorCodeOf(int status) {
        return switch (status) {
            case 400 -> CommonErrorCode.VALIDATION_ERROR;
            case 401 -> CommonErrorCode.UNAUTHORIZED;
            case 403 -> CommonErrorCode.FORBIDDEN;
            case 404 -> CommonErrorCode.ENDPOINT_NOT_FOUND;
            case 405 -> CommonErrorCode.METHOD_NOT_ALLOWED;
            case 413 -> GatewayErrorCode.PAYLOAD_TOO_LARGE;
            case 415 -> CommonErrorCode.UNSUPPORTED_MEDIA_TYPE;
            case 428 -> CommonErrorCode.PRECONDITION_REQUIRED;
            case 500 -> CommonErrorCode.INTERNAL_ERROR;
            case 503 -> CommonErrorCode.SERVICE_UNAVAILABLE;
            default -> null;
        };
    }

    private Mono<Void> write(ServerWebExchange exchange, ErrorCode errorCode, Throwable error) {
        ServerHttpResponse response = exchange.getResponse();
        HttpHeaders headers = response.getHeaders();
        // 헤더만 받고 끊긴 경우 서비스가 보낸 ETag · Set-Cookie 등이 남아 있다
        headers.clear();
        // 없는 경로는 Spring이 CORS 헤더를 붙이지 않는다. 브라우저가 오류 본문을 읽을 수 있게 같은 설정으로 붙인다
        CorsConfiguration cors = corsConfigurations.getCorsConfiguration(exchange);
        corsProcessor.process(cors, exchange);
        if (error instanceof ErrorResponse errorResponse) {
            headers.putAll(errorResponse.getHeaders()); // 405의 Allow
        }
        response.setStatusCode(HttpStatusCode.valueOf(errorCode.status()));
        headers.setContentType(MediaType.APPLICATION_JSON);
        byte[] body = jsonMapper.writeValueAsBytes(ApiResponse.error(errorCode));
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }

    /** 요청 ID, 라우트 이름, 오류 종류만 남긴다. 원인을 모르는 500은 찾을 수 있게 호출 위치도 남긴다. */
    private static void logServerError(ServerWebExchange exchange, Throwable error, int status) {
        if (status < 500) {
            return;
        }
        String requestId = exchange.getRequest().getId();
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        String routeId = route == null ? "-" : route.getId();
        boolean committed = exchange.getResponse().isCommitted();
        if (status == 500) {
            log.error("unexpected error: requestId={}, route={}, committed={}, error={}",
                    requestId, routeId, committed, describe(error));
        } else {
            log.warn("request failed: requestId={}, route={}, status={}, committed={}, reason={}",
                    requestId, routeId, status, committed, error.getClass().getName());
        }
    }

    /** 메시지를 뺀 스택 트레이스. 예외를 그대로 넘기면 메시지와 Reactor가 덧붙인 요청 경로까지 로그에 남는다. */
    private static String describe(Throwable error) {
        StringBuilder text = new StringBuilder();
        Throwable current = error;
        for (int i = 0; current != null && i < MAX_CAUSES; i++) {
            text.append(i == 0 ? "" : "\nCaused by: ").append(current.getClass().getName());
            StackTraceElement[] frames = current.getStackTrace();
            for (int j = 0; j < Math.min(frames.length, MAX_FRAMES); j++) {
                text.append("\n\tat ").append(frames[j]);
            }
            current = current.getCause();
        }
        return text.toString();
    }

    /** 서버가 연결을 끊게 하는 신호. 원인은 위에서 이미 남겼다. */
    private static class ResponseAbortedException extends RuntimeException {

        ResponseAbortedException() {
            super("response aborted", null, false, false);
        }
    }
}
