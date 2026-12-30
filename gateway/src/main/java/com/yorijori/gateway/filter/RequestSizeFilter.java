package com.yorijori.gateway.filter;

import java.util.concurrent.atomic.AtomicLong;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 요청 본문의 크기를 제한한다. 넘으면 413이고, 응답은 GatewayErrorHandler가 공통 형식으로 만든다.
 *
 * <p>기본 제공 RequestSize 필터는 Content-Length만 보고 본문 없는 413을 보내서 쓰지 않는다.
 * 여기서는 길이를 적지 않은 요청도 지나가는 바이트를 세어 한도에서 멈춘다. 본문을 모아 두지는 않는다.
 *
 * <p>사진과 음성은 서비스가 정한 한도보다 조금 크게 둔다. 조금 넘은 파일은 서비스가 자기 오류 코드로 답한다.
 */
@Component
class RequestSizeFilter implements GlobalFilter, Ordered {

    private static final long MB = 1024 * 1024;

    static final long DEFAULT_LIMIT = MB;
    /** identity-service의 요청 한도 6MB(사진 5MB)보다 크게 */
    static final long PROFILE_IMAGE_LIMIT = 7 * MB;
    /** combination-service의 음성 한도 8MB보다 크게 */
    static final long VOICE_LIMIT = 9 * MB;

    /** 로그인 확인(-100) 다음. 로그인하지 않은 요청은 크기와 관계없이 401이다. */
    @Override
    public int getOrder() {
        return -90;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        long limit = limitOf(request);
        long declared = request.getHeaders().getContentLength();
        if (declared > limit) {
            return Mono.error(tooLarge());
        }
        if (declared >= 0) {
            return chain.filter(exchange); // 적은 길이보다 더 보낸 바이트는 서버가 본문으로 넘기지 않는다
        }
        return chain.filter(exchange.mutate().request(new CountedRequest(request, limit)).build());
    }

    static long limitOf(ServerHttpRequest request) {
        String path = request.getPath().pathWithinApplication().value();
        if (request.getMethod() == HttpMethod.PATCH && path.equals("/api/v1/users/me")) {
            return PROFILE_IMAGE_LIMIT;
        }
        if (request.getMethod() == HttpMethod.POST && path.equals("/api/v1/ai-shopping/transcriptions")) {
            return VOICE_LIMIT;
        }
        return DEFAULT_LIMIT;
    }

    private static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
    }

    private static class CountedRequest extends ServerHttpRequestDecorator {

        private final long limit;

        CountedRequest(ServerHttpRequest request, long limit) {
            super(request);
            this.limit = limit;
        }

        @Override
        public Flux<DataBuffer> getBody() {
            return Flux.defer(() -> {
                AtomicLong received = new AtomicLong();
                return super.getBody().handle((buffer, sink) -> {
                    if (received.addAndGet(buffer.readableByteCount()) > limit) {
                        DataBufferUtils.release(buffer);
                        sink.error(tooLarge());
                    } else {
                        sink.next(buffer);
                    }
                });
            });
        }
    }
}
