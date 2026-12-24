package com.yorijori.gateway.docs;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

class ApiDocsTests {

    private static final HttpServer SERVICES = startServices();

    @AfterAll
    static void stop() {
        SERVICES.stop(0);
    }

    @Nested
    @SpringBootTest(properties = {"SWAGGER_ENABLED=true", "JWT_SECRET=${random.uuid}"})
    @AutoConfigureWebTestClient
    @ActiveProfiles("test")
    class Enabled {

        @Autowired
        private WebTestClient client;

        @DynamicPropertySource
        static void services(DynamicPropertyRegistry registry) {
            String url = "http://localhost:" + SERVICES.getAddress().getPort();
            registry.add("ORDER_SERVICE_URI", () -> url);
            registry.add("COMBINATION_SERVICE_URI", () -> url);
            registry.add("CATALOG_SERVICE_URI", () -> "http://localhost:1");
        }

        @Test
        void uiListsAllServicesWithoutLogin() {
            client.get().uri("/swagger-ui.html").exchange().expectStatus().is3xxRedirection();
            client.get().uri("/swagger-ui/index.html").exchange().expectStatus().isOk();
            client.get().uri("/v3/api-docs/swagger-config").exchange().expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.urls.length()").isEqualTo(6)
                    .jsonPath("$.urls[?(@.name == 'order-service')].url").isEqualTo("/v3/api-docs/order-service");
        }

        @Test
        void showsOnlyPublicPathsAndCallsGateway() {
            for (Map.Entry<String, String> service : Map.of(
                    "order-service", "java", "combination-service", "python").entrySet()) {
                client.get().uri("/v3/api-docs/" + service.getKey()).exchange().expectStatus().isOk()
                        .expectBody()
                        .jsonPath("$.info.title").isEqualTo(service.getValue())
                        .jsonPath("$.paths.length()").isEqualTo(3)
                        .jsonPath("$.paths['/api/v1/x']").exists()
                        .jsonPath("$.paths['/internal/v1/x']").doesNotExist()
                        .jsonPath("$.paths['/actuator/health']").doesNotExist()
                        .jsonPath("$.servers.length()").isEqualTo(1)
                        .jsonPath("$.servers[0].url").isEqualTo("/");
            }
        }

        @Test
        void asksAccessTokenExceptForLoginAndRefresh() {
            for (String service : List.of("order-service", "combination-service")) {
                client.get().uri("/v3/api-docs/" + service).exchange().expectStatus().isOk()
                        .expectBody()
                        .jsonPath("$.components.securitySchemes.accessToken.type").isEqualTo("http")
                        .jsonPath("$.components.securitySchemes.accessToken.scheme").isEqualTo("bearer")
                        .jsonPath("$.paths['/api/v1/x'].get.security[0].accessToken").isArray()
                        .jsonPath("$.paths['/api/v1/x'].delete.security.length()").isEqualTo(1)
                        .jsonPath("$.paths['/api/v1/x'].delete.security[0].other").isArray()
                        .jsonPath("$.paths['/api/v1/x'].delete.security[0].accessToken").isArray()
                        .jsonPath("$.paths['/api/v1/auth/oauth/{provider}/login'].post.security").doesNotExist()
                        .jsonPath("$.paths['/api/v1/auth/oauth/{provider}/login'].get.security").exists()
                        .jsonPath("$.paths['/api/v1/auth/token/refresh'].post.security[0].refreshToken").isArray()
                        .jsonPath("$.paths['/api/v1/auth/token/refresh'].post.security[0].accessToken").doesNotExist();
            }
        }

        @Test
        void hidesHeadersFilledByServers() {
            for (String service : List.of("order-service", "combination-service")) {
                client.get().uri("/v3/api-docs/" + service).exchange().expectStatus().isOk()
                        .expectBody()
                        .jsonPath("$.paths['/api/v1/x'].parameters.length()").isEqualTo(1)
                        .jsonPath("$.paths['/api/v1/x'].parameters[0].name").isEqualTo("Accept-Language")
                        .jsonPath("$.paths['/api/v1/x'].get.parameters.length()").isEqualTo(2)
                        .jsonPath("$.paths['/api/v1/x'].get.parameters[0].name").isEqualTo("Idempotency-Key")
                        .jsonPath("$.paths['/api/v1/x'].get.parameters[1].in").isEqualTo("query")
                        .jsonPath("$.components.securitySchemes.internalKey").doesNotExist()
                        .jsonPath("$.components.securitySchemes.refreshToken.name").isEqualTo("refresh_token")
                        .jsonPath("$.components.securitySchemes.accessToken").exists();
            }
        }

        @Test
        void doesNotKeepTokenInBrowser() {
            client.get().uri("/v3/api-docs/swagger-config").exchange().expectStatus().isOk()
                    .expectBody().jsonPath("$.persistAuthorization").doesNotExist();
        }

        @Test
        void keepsTokenWhenSwitchingService() {
            client.get().uri("/swagger-ui/swagger-initializer.js").exchange().expectStatus().isOk()
                    .expectBody(String.class).value(script -> assertThat(script)
                            .contains("SwaggerUIBundle.plugins.DownloadUrl,", "restoreAuthorization", "/v3/api-docs/swagger-config"));
        }

        @Test
        void stoppedServiceFailsAlone() {
            client.get().uri("/v3/api-docs/catalog-service").exchange().expectStatus().isEqualTo(502);
            client.get().uri("/v3/api-docs/identity-service").exchange().expectStatus().isEqualTo(502);
            client.get().uri("/v3/api-docs/order-service").exchange().expectStatus().isOk();
            client.get().uri("/v3/api-docs/unknown").exchange().expectStatus().isNotFound();
        }

        @Test
        void otherPathsStayProtected() {
            client.get().uri("/internal/v1/x").exchange().expectStatus().isBadRequest();
        }
    }

    @Nested
    @SpringBootTest(properties = "JWT_SECRET=${random.uuid}")
    @AutoConfigureWebTestClient
    @ActiveProfiles("test")
    class DisabledByDefault {

        @Autowired
        private WebTestClient client;

        @Test
        void servesNoDocs() {
            for (String path : new String[] {"/swagger-ui.html", "/swagger-ui/index.html",
                    "/webjars/swagger-ui/index.html", "/v3/api-docs",
                    "/v3/api-docs/swagger-config", "/v3/api-docs/order-service", "/openapi.json"}) {
                client.get().uri(path).exchange().expectStatus().isNotFound();
            }
        }
    }

    private static HttpServer startServices() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            serve(server, "/v3/api-docs", "java");
            serve(server, "/openapi.json", "python");
            server.start();
            assertThat(server.getAddress().getPort()).isPositive();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void serve(HttpServer server, String path, String title) {
        byte[] body = """
                {"openapi":"3.1.0","info":{"title":"%s"},"servers":[{"url":"http://10.0.0.1:8086"}],
                 "paths":{
                  "/api/v1/x":{
                   "parameters":[{"name":"x-user-id","in":"header"},{"name":"Accept-Language","in":"header"}],
                   "get":{"parameters":[{"name":"X-User-Id","in":"header"},{"name":"Idempotency-Key","in":"header"},
                                        {"name":"X-User-Id","in":"query"}]},
                   "delete":{"security":[{"other":[]}]}},
                  "/api/v1/auth/oauth/{provider}/login":{"post":{},"get":{}},
                  "/api/v1/auth/token/refresh":{"post":{"security":[{"refreshToken":[]}]}},
                  "/internal/v1/x":{"post":{"security":[{"internalKey":[]}]}},"/actuator/health":{}},
                 "components":{"securitySchemes":{
                  "internalKey":{"type":"apiKey","in":"header","name":"X-Internal-Key"},
                  "refreshToken":{"type":"apiKey","in":"cookie","name":"refresh_token"}}}}""".formatted(title)
                .getBytes(StandardCharsets.UTF_8);
        server.createContext(path, exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }
}
