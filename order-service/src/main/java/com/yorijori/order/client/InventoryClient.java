package com.yorijori.order.client;

import com.yorijori.common.response.ApiResponse;
import feign.FeignException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * 상품 서비스 재고 예약·확정·해제 (API-CAT-I04, 백엔드 검증 전용).
 * inventory-test 프로필에서만 빈이 생긴다. 일반 실행에서는 이 클래스가 없어 결제가 재고 API를 부르지 않는다.
 *
 * 명세 CAT-I04: 같은 commandId·같은 요청은 처음 결과(부족 결과 포함)를 그대로 돌려준다.
 * 그래서 응답이 없거나(5xx·타임아웃) 처리 중(409 COMMAND_IN_PROGRESS)이면 같은 명령 ID로 다시 확인한다.
 * 그래도 모르면 {@link Unknown}을 던진다. 부르는 쪽은 결과를 모르는 채로 재고를 임의로 해제하지 않는다.
 */
@Component
@Profile("inventory-test")
public class InventoryClient {

    private static final Logger log = LoggerFactory.getLogger(InventoryClient.class);

    public enum Operation { RESERVE, COMMIT, RELEASE }

    /** 상품 서비스가 처리한 결과. status: RESERVED | COMMITTED | RELEASED | INSUFFICIENT | SOLD_OUT. */
    public record Result(String status, int availableQuantity, long inventoryVersion) {}

    /** 상품 서비스가 처리하지 않고 거절했다 (4xx 또는 503 INVENTORY_NOT_READY). 재고는 바뀌지 않았다. */
    public static final class Rejected extends RuntimeException {
        private final int httpStatus;
        private final String code;

        public Rejected(int httpStatus, String code) {
            super("재고 요청 거절 " + httpStatus + " " + code);
            this.httpStatus = httpStatus;
            this.code = code;
        }

        public int httpStatus() {
            return httpStatus;
        }

        public String code() {
            return code;
        }
    }

    /** 여러 번 다시 물어도 결과를 모른다. 처리됐을 수도 있으므로 같은 명령 ID로 나중에 확인해야 한다. */
    public static final class Unknown extends RuntimeException {
        public Unknown(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static final int MAX_ATTEMPTS = 3;

    private final CatalogApi api;
    private final String internalKey;
    private final ObjectMapper json;
    private final long backoffMillis;

    @Autowired // 생성자가 둘이라 Spring이 쓸 생성자를 지정한다 (아래 것은 테스트용)
    public InventoryClient(CatalogApi api, @Value("${clients.internal-key:}") String internalKey, ObjectMapper json) {
        this(api, internalKey, json, 200);
    }

    InventoryClient(CatalogApi api, String internalKey, ObjectMapper json, long backoffMillis) {
        this.api = api;
        this.internalKey = internalKey == null ? "" : internalKey;
        this.json = json;
        this.backoffMillis = backoffMillis;
        log.warn("재고 검증 모드(inventory-test): 결제할 때 상품 서비스 재고 API(API-CAT-I04)를 부른다. 공개 환경에서 켜지 않는다");
    }

    /** 명령 1건을 보낸다. 응답을 모르면 같은 commandId로 최대 {@value #MAX_ATTEMPTS}번까지 보낸다. */
    public Result send(String commandId, String orderId, Operation operation, String skuId, int quantity) {
        CatalogApi.InventoryRequest request = new CatalogApi.InventoryRequest(commandId, orderId, operation.name(),
                List.of(new CatalogApi.InventoryItem(skuId, quantity)));
        RuntimeException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            if (attempt > 1) {
                pause(attempt);
            }
            try {
                Result result = result(api.operateInventory(internalKey, request));
                log.info("재고 {} command={} order={} sku={} quantity={} → {} available={} version={} attempt={}",
                        operation, commandId, orderId, skuId, quantity, result.status(), result.availableQuantity(),
                        result.inventoryVersion(), attempt);
                return result;
            } catch (Unknown e) {
                last = e; // 규격과 다른 성공 응답 → 같은 명령으로 다시 확인
            } catch (RuntimeException e) {
                FeignException feign = feignCause(e);
                if (feign != null) {
                    String code = errorCode(feign);
                    int status = feign.status();
                    boolean inProgress = status == 409 && "COMMAND_IN_PROGRESS".equals(code);
                    boolean notReady = status == 503 && "INVENTORY_NOT_READY".equals(code);
                    if ((status >= 400 && status < 500 && !inProgress) || notReady) {
                        log.warn("재고 {} command={} order={} sku={} 거절 {} {}", operation, commandId, orderId, skuId,
                                status, code);
                        throw new Rejected(status, code);
                    }
                }
                last = e; // 5xx·타임아웃·처리 중·서킷 열림 → 같은 명령으로 다시 확인
            }
            log.warn("재고 {} command={} order={} 응답 확인 실패 ({}/{})", operation, commandId, orderId, attempt,
                    MAX_ATTEMPTS);
        }
        throw new Unknown("재고 " + operation + " 결과를 확인하지 못했어요 command=" + commandId, last);
    }

    private static Result result(ApiResponse<CatalogApi.InventoryResponse> body) {
        if (body == null || !body.success() || body.data() == null || body.data().results() == null
                || body.data().results().size() != 1) {
            throw new Unknown("재고 응답 형식이 달라요", null);
        }
        CatalogApi.InventoryResult r = body.data().results().get(0);
        if (r.status() == null || r.availableQuantity() == null || r.inventoryVersion() == null) {
            throw new Unknown("재고 응답 형식이 달라요", null);
        }
        try {
            return new Result(r.status(), r.availableQuantity(), Long.parseLong(r.inventoryVersion()));
        } catch (NumberFormatException e) {
            throw new Unknown("재고 버전 형식이 달라요", e);
        }
    }

    /** 오류 응답 {success:false, error:{code}}에서 code를 꺼낸다. 없으면 null. */
    private String errorCode(FeignException e) {
        try {
            String body = e.contentUTF8();
            if (body == null || body.isBlank()) {
                return null;
            }
            JsonNode code = json.readTree(body).path("error").path("code");
            return code.isString() ? code.asString() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static FeignException feignCause(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof FeignException f) {
                return f;
            }
        }
        return null;
    }

    private void pause(int attempt) {
        if (backoffMillis <= 0) {
            return;
        }
        try {
            Thread.sleep(backoffMillis * (attempt - 1));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unknown("재고 확인 중 중단됐어요", e);
        }
    }
}
