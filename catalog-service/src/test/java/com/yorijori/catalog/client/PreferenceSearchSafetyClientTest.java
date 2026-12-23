package com.yorijori.catalog.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import com.yorijori.catalog.config.SearchProperties;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.security.ServiceRequestAuth;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class PreferenceSearchSafetyClientTest {
    private SearchProperties properties(String url) {
        return new SearchProperties(null,"d1",Set.of("MILK"),List.of(),false,null,url);
    }

    @Test
    void readsCurrentInternalContractWithConfiguredCredentials() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://preference.test/internal/v1/users/member-1/allergens"))
                .andExpect(header("X-Internal-Key","test-only"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andRespond(withSuccess("""
                        {"success":true,"data":{"allergenCodes":["MILK"],"customAllergens":[],
                         "dictionaryVersion":"d1","constraintVersion":"7"},"error":null}
                        """, MediaType.APPLICATION_JSON));
        var client = new PreferenceSearchSafetyClient(properties("https://preference.test"),
                new ServiceRequestAuth("test-only"),builder.build());
        assertEquals(List.of("MILK"),client.current("member-1").allergenCodes());
        server.verify();
    }

    @Test
    void upstreamFailureCannotBecomeAnEmptyAllergyList() {
        for (HttpStatus status : List.of(HttpStatus.NOT_FOUND,HttpStatus.SERVICE_UNAVAILABLE,HttpStatus.FOUND)) {
            var builder = RestClient.builder();
            var server = MockRestServiceServer.bindTo(builder).build();
            server.expect(anything()).andRespond(withStatus(status));
            var client = new PreferenceSearchSafetyClient(properties("https://preference.test"),
                new ServiceRequestAuth("test-only"),builder.build());
            BusinessException error = assertThrows(BusinessException.class,() -> client.current("member-1"));
            assertEquals("SAFETY_CONTEXT_NOT_READY",error.getErrorCode().code());
            assertNull(error.getCause());
            server.verify();
        }
    }

    @Test
    void unsetCredentialsAndMalformedBaseAreRejectedWithoutRequests() {
        for (String url : List.of("", "https://preference.test", "file:///tmp/unsafe", "https://user:password@preference.test")) {
            var auth = new ServiceRequestAuth(url.equals("https://preference.test") ? "" : "test-only");
            var builder = RestClient.builder();
            var server = MockRestServiceServer.bindTo(builder).build();
            var client = new PreferenceSearchSafetyClient(properties(url),auth,builder.build());
            assertThrows(BusinessException.class,() -> client.current("member-1"));
            server.verify();
        }
    }
}
