package com.yorijori.order.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.order.domain.OrderErrorCode;
import feign.Feign;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.cloud.openfeign.support.SpringMvcContract;

/**
 * 커뮤니티(API-COM-I01)·조합(API-CMB-I01) 조회 때 X-Internal-Key가 실제 HTTP 요청에 실려 나가는지,
 * 키 값이 로그·예외에 남지 않는지 확인한다. CatalogClientTest(#147)와 같은 방식으로 가짜 서버를 부른다.
 */
@ExtendWith(OutputCaptureExtension.class)
class InternalKeyClientsTest {

    private static final String KEY = "test-only-internal-key-9c2e";
    private static final String FEED_PATH = "/internal/v1/feeds/feed1/composition";
    private static final String COMBO_PATH = "/internal/v1/combinations/cmb1/snapshot";

    private HttpServer server;
    private final Map<String, List<String>> receivedKeys = new ConcurrentHashMap<>();
    private volatile int status = 200;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        for (String path : List.of(FEED_PATH, COMBO_PATH)) {
            server.createContext(path, exchange -> {
                List<String> keys = exchange.getRequestHeaders().get(CatalogApi.INTERNAL_KEY_HEADER);
                receivedKeys.put(path, keys == null ? List.of() : List.copyOf(keys));
                byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
        }
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    private CommunityApi communityApi() {
        CommunityApi.FeedComposition feed = new CommunityApi.FeedComposition("feed1", "피드 조합", null, "작성자", 4,
                List.of(new CommunityApi.FeedItem("5000072", 1)));
        return Feign.builder()
                .contract(new SpringMvcContract())
                .decoder((response, type) -> ApiResponse.ok(feed))
                .target(CommunityApi.class, url());
    }

    private CombinationApi combinationApi() {
        CombinationApi.Snapshot snapshot = new CombinationApi.Snapshot("cmb1", "AI 조합", null, 1, null, null, null,
                List.of(new CombinationApi.SnapshotItem("5000072", null, 1, "MAIN")), 0);
        return Feign.builder()
                .contract(new SpringMvcContract())
                .decoder((response, type) -> ApiResponse.ok(snapshot))
                .target(CombinationApi.class, url());
    }

    @Test
    void 피드_구성을_조회할_때_내부_키를_헤더로_보낸다() {
        Composition c = new CommunityClient(communityApi(), KEY).getFeedComposition("feed1");

        assertThat(receivedKeys.get(FEED_PATH)).containsExactly(KEY);
        assertThat(c.items()).hasSize(1);
        assertThat(c.headcount()).isEqualTo(4); // COM-I01 servings → 결제 때 purchased_combination.servings
    }

    @Test
    void 피드_인원이_없거나_잘못된_값이면_비워_둔다() {
        for (Integer bad : java.util.Arrays.asList(null, 0, -1)) {
            CommunityApi.FeedComposition feed = new CommunityApi.FeedComposition("feed1", "피드 조합", null, "작성자",
                    bad, List.of(new CommunityApi.FeedItem("5000072", 1)));
            CommunityApi api = Feign.builder().contract(new SpringMvcContract())
                    .decoder((response, type) -> ApiResponse.ok(feed)).target(CommunityApi.class, url());

            assertThat(new CommunityClient(api, KEY).getFeedComposition("feed1").headcount()).isNull();
        }
    }

    @Test
    void 조합_스냅샷을_조회할_때_내부_키를_헤더로_보낸다() {
        Composition c = new CombinationClient(combinationApi(), KEY).getSnapshot("cmb1", "42");

        assertThat(receivedKeys.get(COMBO_PATH)).containsExactly(KEY);
        assertThat(c.items()).hasSize(1);
    }

    @Test
    void 커뮤니티가_키를_거절하면_오류이고_키_값은_예외와_로그에_남지_않는다(CapturedOutput output) {
        status = 401;
        CommunityClient client = new CommunityClient(communityApi(), KEY);

        assertThatThrownBy(() -> client.getFeedComposition("feed1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> {
                    assertThat(((BusinessException) e).getErrorCode()).isNotEqualTo(OrderErrorCode.SOURCE_NOT_FOUND);
                    for (Throwable t = e; t != null; t = t.getCause()) {
                        assertThat(String.valueOf(t.getMessage())).doesNotContain(KEY);
                    }
                });
        assertThat(output.getAll()).doesNotContain(KEY);
    }
}
