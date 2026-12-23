package com.yorijori.catalog.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.security.ServiceRequestAuth;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class IdentityAccountClientTest {
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final ServiceRequestAuth auth = new ServiceRequestAuth("test-only");
    private final IdentityAccountClient client = new IdentityAccountClient("https://identity.test/", auth, builder.build());

    private void respond(String id, String key, String status) {
        server.expect(requestTo("https://identity.test/internal/v1/users/u1/lifecycle"))
                .andExpect(header("X-Internal-Key", "test-only"))
                .andRespond(withSuccess("""
                        {"success":true,"data":{"userId":"%s","lifecycleKey":"%s","status":"%s"}}
                        """.formatted(id, key, status), MediaType.APPLICATION_JSON));
    }

    @Test
    void onlyMatchingActiveAccountIsAccepted() {
        respond("u1", "u1", "ACTIVE");
        respond("u1", "u1", "WITHDRAWN");
        respond("u2", "u1", "ACTIVE");
        respond("u1", "other", "ACTIVE");
        respond("u1", "u1", "UNKNOWN");
        server.expect(anything()).andRespond(withServerError());
        client.requireActive("u1");
        assertEquals("ACCOUNT_BLOCKED", assertThrows(BusinessException.class,
                () -> client.requireActive("u1")).getErrorCode().code());
        for (int i = 0; i < 4; i++) {
            assertEquals("SEARCH_HISTORY_NOT_READY", assertThrows(BusinessException.class,
                    () -> client.requireActive("u1")).getErrorCode().code());
        }
        server.verify();
    }

    @Test
    void noRequestForMissingOrInvalidBase() {
        for (String url : List.of("", "file:///invalid", "http://user@identity.test")) {
            var invalid = new IdentityAccountClient(url, auth, builder.build());
            assertThrows(BusinessException.class, () -> invalid.requireActive("u1"));
        }
        server.verify();
    }
}
