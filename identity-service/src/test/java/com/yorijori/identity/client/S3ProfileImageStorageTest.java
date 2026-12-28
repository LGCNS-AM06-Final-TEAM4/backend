package com.yorijori.identity.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.identity.config.ProfileImageProperties;
import com.yorijori.identity.domain.ProfileImageType;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

/** S3 대신 로컬 HTTP 서버로 보낸 요청을 확인합니다. 실제 AWS는 부르지 않습니다. */
class S3ProfileImageStorageTest {

    private final List<String> requests = new ArrayList<>();
    private int status = 200;
    private HttpServer server;
    private S3Client s3;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " "
                    + exchange.getRequestHeaders().getFirst("Content-Type"));
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        s3 = S3Client.builder()
                .endpointOverride(URI.create("http://localhost:" + server.getAddress().getPort()))
                .region(Region.AP_NORTHEAST_2)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .httpClient(UrlConnectionHttpClient.create())
                .forcePathStyle(true)
                .build();
    }

    @AfterEach
    void tearDown() {
        s3.close();
        server.stop(0);
    }

    @Test
    void uploadsUnderPrefixWithDetectedTypeAndReturnsPublicUrl() {
        String first = storage().upload(new byte[] {1, 2, 3}, ProfileImageType.JPEG);
        String second = storage().upload(new byte[] {1, 2, 3}, ProfileImageType.PNG);

        // 공개 주소에 회원 정보가 들어가지 않고, 올릴 때마다 주소가 달라 CDN 캐시에 옛 사진이 남지 않는다
        assertThat(first).matches("https://cdn\\.example/images/profile/[0-9a-f-]{36}\\.jpg");
        assertThat(second).matches("https://cdn\\.example/images/profile/[0-9a-f-]{36}\\.png");
        assertThat(requests).containsExactly(
                "PUT /bucket" + URI.create(first).getPath() + " image/jpeg",
                "PUT /bucket" + URI.create(second).getPath() + " image/png");
    }

    @Test
    void s3ErrorIsServiceUnavailable() {
        status = 403;
        assertThatThrownBy(() -> storage().upload(new byte[] {1}, ProfileImageType.PNG))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.SERVICE_UNAVAILABLE));
    }

    @Test
    void deletesImageUploadedHere() {
        String url = storage().upload(new byte[] {1}, ProfileImageType.PNG);
        requests.clear();

        storage().delete(url);

        assertThat(requests).hasSize(1).first().asString().startsWith("DELETE /bucket" + URI.create(url).getPath());
    }

    /** 소셜 로그인으로 받은 사진이나 다른 폴더의 파일은 우리가 올린 프로필 사진이 아니다. */
    @ParameterizedTest
    @ValueSource(strings = {
            "https://lh3.googleusercontent.com/images/profile/a.png",
            "https://cdn.example/images/products/a.png",
            "https://cdn.example.evil/images/profile/a.png",
            "https://cdn.example/images/profile/"})
    void otherImagesAreNotDeleted(String url) {
        storage().delete(url);
        assertThat(requests).isEmpty();
    }

    @Test
    void deleteFailureIsIgnored() {
        status = 403;
        assertThatCode(() -> storage().delete("https://cdn.example/images/profile/a.png")).doesNotThrowAnyException();
        assertThat(requests).isNotEmpty();
    }

    private S3ProfileImageStorage storage() {
        return new S3ProfileImageStorage(s3,
                new ProfileImageProperties("bucket", "images/profile", "https://cdn.example"));
    }
}
