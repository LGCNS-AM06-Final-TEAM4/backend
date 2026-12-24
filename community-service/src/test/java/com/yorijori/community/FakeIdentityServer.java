package com.yorijori.community;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/** 테스트용 identity-service. 받은 요청을 기록하고 정해 둔 응답을 준다. */
public class FakeIdentityServer {

    /** "메서드 경로 내부키 본문" */
    public final List<String> requests = new CopyOnWriteArrayList<>();
    /** 0이면 응답하지 않고 연결을 끊는다. */
    public volatile int status;
    public volatile String body;
    public volatile long delayMillis;

    private final HttpServer server;

    public FakeIdentityServer() {
        try {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/", this::respond);
        server.start();
    }

    public String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    public void stop() {
        server.stop(0);
    }

    public void returnsUser(String userId, String nickname, String profileImageUrl) {
        status = 200;
        delayMillis = 0;
        body = """
                {"success":true,"data":{"items":[{"userId":"%s","nickname":"%s","profileImageUrl":"%s"}],
                 "notFoundIds":[]},"error":null}""".formatted(userId, nickname, profileImageUrl);
    }

    private void respond(HttpExchange exchange) throws IOException {
        String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        int responseStatus = status;
        byte[] response = body.getBytes(StandardCharsets.UTF_8);
        requests.add(String.join(" ", exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("X-Internal-Key"), request));
        try (exchange) {
            Thread.sleep(delayMillis);
            if (responseStatus == 0) {
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus, response.length);
            exchange.getResponseBody().write(response);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
