package com.yorijori.order.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yorijori.common.response.ApiResponse;
import feign.FeignException;
import feign.Request;
import feign.Response;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

/** API-CAT-I04 호출: 응답 유실·처리 중이면 같은 명령 ID로 다시 확인, 거절은 다시 보내지 않음. */
class InventoryClientTest {

    private CatalogApi api;
    private InventoryClient client;

    @BeforeEach
    void setUp() {
        api = mock(CatalogApi.class);
        client = new InventoryClient(api, "key", JsonMapper.builder().build(), 0);
    }

    private static ApiResponse<CatalogApi.InventoryResponse> ok(String status, int available, String version) {
        return ApiResponse.ok(new CatalogApi.InventoryResponse("o1", "RESERVE",
                List.of(new CatalogApi.InventoryResult("a", status, available, version))));
    }

    private static FeignException error(int status, String code) {
        Request request = Request.create(Request.HttpMethod.POST, "http://catalog/internal/v1/inventory/operations",
                Map.of(), null, StandardCharsets.UTF_8, null);
        String body = code == null ? "" : "{\"success\":false,\"data\":null,\"error\":{\"code\":\"" + code + "\",\"message\":\"m\"}}";
        Response response = Response.builder().status(status).reason("x").request(request).headers(Map.of())
                .body(body, StandardCharsets.UTF_8).build();
        return FeignException.errorStatus("CatalogApi#operateInventory", response);
    }

    @Test
    void inventory_test_프로필에서_Spring이_빈을_만들_수_있다() {
        // 생성자가 둘이라 @Autowired가 없으면 기동 실패(No default constructor)했던 것을 막는다
        try (var ctx = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().setActiveProfiles("inventory-test");
            ctx.registerBean(CatalogApi.class, () -> api);
            ctx.registerBean(tools.jackson.databind.ObjectMapper.class, () -> JsonMapper.builder().build());
            ctx.register(InventoryClient.class);
            ctx.refresh();

            assertThat(ctx.getBean(InventoryClient.class)).isNotNull();
        }
    }

    @Test
    void 결과를_받으면_상태_가용수량_버전을_돌려준다() {
        when(api.operateInventory(eq("key"), any())).thenReturn(ok("RESERVED", 3, "1"));

        InventoryClient.Result r = client.send("r1", "o1", InventoryClient.Operation.RESERVE, "a", 2);

        assertThat(r).isEqualTo(new InventoryClient.Result("RESERVED", 3, 1L));
        ArgumentCaptor<CatalogApi.InventoryRequest> sent = ArgumentCaptor.forClass(CatalogApi.InventoryRequest.class);
        verify(api).operateInventory(eq("key"), sent.capture());
        assertThat(sent.getValue()).isEqualTo(new CatalogApi.InventoryRequest("r1", "o1", "RESERVE",
                List.of(new CatalogApi.InventoryItem("a", 2))));
    }

    @Test
    void 응답이_없으면_같은_명령_ID로_다시_확인한다() {
        when(api.operateInventory(eq("key"), any()))
                .thenThrow(error(500, null))
                .thenThrow(error(409, "COMMAND_IN_PROGRESS"))
                .thenReturn(ok("COMMITTED", 3, "2"));

        InventoryClient.Result r = client.send("c1", "o1", InventoryClient.Operation.COMMIT, "a", 2);

        assertThat(r.status()).isEqualTo("COMMITTED");
        ArgumentCaptor<CatalogApi.InventoryRequest> sent = ArgumentCaptor.forClass(CatalogApi.InventoryRequest.class);
        verify(api, times(3)).operateInventory(eq("key"), sent.capture());
        assertThat(sent.getAllValues()).extracting(CatalogApi.InventoryRequest::commandId).containsOnly("c1");
    }

    @Test
    void 세_번_모두_모르면_Unknown() {
        when(api.operateInventory(eq("key"), any())).thenThrow(error(502, null));

        assertThatThrownBy(() -> client.send("c1", "o1", InventoryClient.Operation.COMMIT, "a", 2))
                .isInstanceOf(InventoryClient.Unknown.class);
        verify(api, times(InventoryClient.MAX_ATTEMPTS)).operateInventory(eq("key"), any());
    }

    @Test
    void 예약_상태_불일치는_다시_보내지_않고_거절() {
        when(api.operateInventory(eq("key"), any())).thenThrow(error(409, "INVALID_RESERVATION_STATE"));

        assertThatThrownBy(() -> client.send("r1", "o1", InventoryClient.Operation.RESERVE, "a", 2))
                .isInstanceOfSatisfying(InventoryClient.Rejected.class,
                        e -> assertThat(e.code()).isEqualTo("INVALID_RESERVATION_STATE"));
        verify(api, times(1)).operateInventory(eq("key"), any());
    }

    @Test
    void 재고_미확인_503은_처리되지_않은_것이라_거절() {
        when(api.operateInventory(eq("key"), any())).thenThrow(error(503, "INVENTORY_NOT_READY"));

        assertThatThrownBy(() -> client.send("r1", "o1", InventoryClient.Operation.RESERVE, "a", 2))
                .isInstanceOfSatisfying(InventoryClient.Rejected.class, e -> assertThat(e.httpStatus()).isEqualTo(503));
        verify(api, times(1)).operateInventory(eq("key"), any());
    }

    @Test
    void 규격과_다른_성공_응답은_같은_명령으로_다시_확인한다() {
        when(api.operateInventory(eq("key"), any()))
                .thenReturn(ApiResponse.ok(new CatalogApi.InventoryResponse("o1", "RESERVE", List.of())))
                .thenReturn(ok("SOLD_OUT", 0, "4"));

        InventoryClient.Result r = client.send("r1", "o1", InventoryClient.Operation.RESERVE, "a", 1);

        assertThat(r).isEqualTo(new InventoryClient.Result("SOLD_OUT", 0, 4L));
        verify(api, times(2)).operateInventory(eq("key"), any());
    }
}
