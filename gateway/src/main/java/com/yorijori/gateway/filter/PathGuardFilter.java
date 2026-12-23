package com.yorijori.gateway.filter;

import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * 모든 요청에서 라우팅보다 먼저 경로를 검사해 내부 API로 돌아 들어가는 경로를 막는다.
 *
 * <p>Gateway의 GlobalFilter는 라우트가 매칭된 뒤에만 실행되므로, 라우트가 없는 경로나 actuator까지 막으려고
 * 가장 앞 순서의 WebFilter로 둔다. 모든 라우트(고정 URI인 combination 포함)와 gateway 자신의 actuator에 적용된다.
 *
 * <p>거부(400) 조건
 * <ul>
 *   <li>원본 경로에 인코딩된 점 · 슬래시 · 역슬래시 · 세미콜론 · 퍼센트(%2e, %2f, %5c, %3b, %25 → 이중 인코딩)나 제어 문자 인코딩(%00~%1f)</li>
 *   <li>원본 또는 디코딩한 경로에 역슬래시, 세미콜론, 제어 문자, 또는 "." · ".." 세그먼트</li>
 *   <li>/internal 아래 경로 (서비스 간 내부 API는 외부에 열지 않는다)</li>
 *   <li>/actuator 아래 경로 중 gateway 자신의 /actuator/health 와 그 하위(liveness · readiness)를 뺀 나머지</li>
 * </ul>
 *
 * <p>응답은 공통 에러 형식이다: {"success":false,"data":null,"error":{"code":"VALIDATION_ERROR","message":...}}
 */
@Component
public class PathGuardFilter implements WebFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(PathGuardFilter.class);

    static final String ALLOWED_ACTUATOR_PATH = "/actuator/health";

    static final String REJECT_MESSAGE = "허용되지 않는 요청 경로예요";

    private static final String[] FORBIDDEN_ENCODINGS = {"%2e", "%2f", "%5c", "%3b", "%25"};

    private final JsonMapper jsonMapper;

    public PathGuardFilter(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String rawPath = exchange.getRequest().getURI().getRawPath();
        Optional<String> reason = rejectReason(rawPath);
        if (reason.isEmpty()) {
            return chain.filter(exchange);
        }
        // 경로 원문은 남기지 않는다 (요청 ID와 사유만)
        log.warn("blocked request path: requestId={}, reason={}", exchange.getRequest().getId(), reason.get());
        return reject(exchange);
    }

    /** 막아야 하는 경로면 사유를, 통과시킬 경로면 빈 값을 돌려준다. */
    static Optional<String> rejectReason(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return Optional.empty();
        }
        String rawLower = rawPath.toLowerCase(Locale.ROOT);
        for (String encoded : FORBIDDEN_ENCODINGS) {
            if (rawLower.contains(encoded)) {
                return Optional.of("encoded-separator");
            }
        }
        if (containsEncodedControlChar(rawLower)) {
            return Optional.of("encoded-control-char");
        }

        String decoded = percentDecode(rawPath);
        if (decoded == null) {
            return Optional.of("malformed-encoding");
        }
        for (String path : new String[] {rawPath, decoded}) {
            if (path.indexOf('\\') >= 0 || path.indexOf(';') >= 0) {
                return Optional.of("backslash-or-semicolon");
            }
            if (containsControlChar(path)) {
                return Optional.of("control-char");
            }
            if (hasDotSegment(path)) {
                return Optional.of("dot-segment");
            }
        }

        String lower = decoded.toLowerCase(Locale.ROOT);
        if (isUnder(lower, "/internal")) {
            return Optional.of("internal-path");
        }
        // 점 세그먼트(/actuator/health/../env)는 위에서 이미 막혔으므로 여기서는 접두어만 본다
        if (isUnder(lower, "/actuator") && !isUnder(decoded, ALLOWED_ACTUATOR_PATH)) {
            return Optional.of("actuator-path");
        }
        return Optional.empty();
    }

    private static boolean isUnder(String path, String prefix) {
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }

    private static boolean hasDotSegment(String path) {
        for (String segment : path.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsControlChar(String path) {
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return true;
            }
        }
        return false;
    }

    /** %00~%1f, %7f */
    private static boolean containsEncodedControlChar(String rawLower) {
        int i = rawLower.indexOf('%');
        while (i >= 0 && i + 2 < rawLower.length()) {
            char hi = rawLower.charAt(i + 1);
            char lo = rawLower.charAt(i + 2);
            if (((hi == '0' || hi == '1') && Character.digit(lo, 16) >= 0) || (hi == '7' && lo == 'f')) {
                return true;
            }
            i = rawLower.indexOf('%', i + 1);
        }
        return false;
    }

    /** 경로용 퍼센트 디코딩 ('+'는 그대로 둔다). 잘못된 인코딩이면 null. */
    private static String percentDecode(String raw) {
        if (raw.indexOf('%') < 0) {
            return raw;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length());
        int i = 0;
        while (i < raw.length()) {
            int next = raw.indexOf('%', i);
            if (next < 0) {
                next = raw.length();
            }
            // '%' 사이의 일반 문자열은 통째로 UTF-8 바이트로 옮긴다 (서로게이트 쌍이 갈라지지 않게)
            byte[] plain = raw.substring(i, next).getBytes(StandardCharsets.UTF_8);
            out.write(plain, 0, plain.length);
            if (next == raw.length()) {
                break;
            }
            if (next + 2 >= raw.length()) {
                return null;
            }
            int hi = Character.digit(raw.charAt(next + 1), 16);
            int lo = Character.digit(raw.charAt(next + 2), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out.write((hi << 4) + lo);
            i = next + 3;
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private Mono<Void> reject(ServerWebExchange exchange) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.valueOf(CommonErrorCode.VALIDATION_ERROR.status()));
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] body = jsonMapper.writeValueAsBytes(ApiResponse.error(CommonErrorCode.VALIDATION_ERROR, REJECT_MESSAGE));
        DataBuffer buffer = response.bufferFactory().wrap(body);
        return response.writeWith(Mono.just(buffer));
    }
}
