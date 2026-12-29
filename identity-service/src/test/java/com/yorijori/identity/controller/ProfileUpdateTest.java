package com.yorijori.identity.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.security.TestJwtProperties;
import com.yorijori.identity.TestImages;
import com.yorijori.identity.client.ProfileImageStorage;
import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.domain.SocialAccount;
import com.yorijori.identity.domain.UserAccount;
import com.yorijori.identity.domain.UserStatus;
import com.yorijori.identity.repository.AuthSessionRepository;
import com.yorijori.identity.repository.SocialAccountRepository;
import com.yorijori.identity.repository.UserAccountRepository;
import com.yorijori.identity.domain.ProfileImageType;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * API-ID-006과 EVT-004 발행을 실제 서버·PostgreSQL·Valkey로 확인합니다. 사진 저장소만 가짜입니다.
 * MockMvc는 multipart를 직접 해석하지 않아 용량 제한과 한글 필드를 검증하지 못합니다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"events.enabled=true", "events.outbox.poll-delay=100ms"})
@ActiveProfiles("pgtest")
@Testcontainers(disabledWithoutDocker = true)
@Tag("postgres")
class ProfileUpdateTest extends TestJwtProperties {

    private static final String STREAM = "identity-events";
    private static final int FIVE_MB = 5 * 1024 * 1024;

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")
            .withUrlParam("currentSchema", "identity");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1").withExposedPorts(6379);

    @LocalServerPort
    private int port;
    @Autowired
    private UserAccountRepository users;
    @Autowired
    private SocialAccountRepository socialAccounts;
    @Autowired
    private AuthSessionRepository sessions;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private JsonMapper json;
    @Autowired
    private FakeStorage storage;

    private String me;

    @BeforeEach
    void setUp() {
        sessions.deleteAll();
        socialAccounts.deleteAll();
        users.deleteAll();
        jdbc.execute("TRUNCATE outbox_event");
        redis.delete(STREAM);
        storage.uploads.clear();
        storage.deletes.clear();
        storage.duringUpload = () -> { };
        storage.failing = false;
        me = save("내닉네임", "https://img/old.png", UserStatus.ACTIVE);
    }

    @Test
    void changesOnlyNickname() {
        Response response = patch(me, form("새이름", null));

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body().get("success").asBoolean()).isTrue();
        assertThat(response.body().get("data").toString()).isEqualTo(
                "{\"userId\":\"%s\",\"nickname\":\"새이름\",\"profileImageUrl\":\"https://img/old.png\"}".formatted(me));
        expectSaved("새이름", "https://img/old.png");
        assertThat(storage.uploads).isEmpty();
        assertThat(storage.deletes).isEmpty();
    }

    @Test
    void changesOnlyImage() {
        Response response = patch(me, form(null, png(100)));

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body().at("/data/nickname").asString()).isEqualTo("내닉네임");
        assertThat(response.body().at("/data/profileImageUrl").asString()).isEqualTo("https://img/new.png");
        expectSaved("내닉네임", "https://img/new.png");
        assertThat(storage.uploads).containsExactly(ProfileImageType.PNG);
        assertThat(storage.deletes).containsExactly("https://img/old.png");
    }

    @Test
    void firstImageHasNothingToDelete() {
        String noImage = save("사진없음", null, UserStatus.ACTIVE);

        assertThat(patch(noImage, form(null, png(100))).status()).isEqualTo(200);
        assertThat(storage.deletes).isEmpty();
    }

    @Test
    void onlyNewImageIsDeletedWhenSaveFailsAfterUpload() {
        storage.duringUpload = () -> save("새이름", null, UserStatus.ACTIVE);

        assertThat(patch(me, form("새이름", png(100))).status()).isEqualTo(409);
        expectSaved("내닉네임", "https://img/old.png");
        assertThat(storage.deletes).containsExactly("https://img/new.png");
    }

    @Test
    void changesBothAndIgnoresDeclaredTypeAndName() {
        // 확장자와 Content-Type이 아니라 파일 내용으로 형식을 정한다
        Response response = patch(me, form("새이름", file("photo.png", TestImages.jpeg())));

        assertThat(response.status()).isEqualTo(200);
        expectSaved("새이름", "https://img/new.jpg");
        assertThat(storage.uploads).containsExactly(ProfileImageType.JPEG);
    }

    @Test
    void savesDecomposedHangulAsComposed() {
        assertThat(patch(me, form(Normalizer.normalize("새이름", Normalizer.Form.NFD), null)).status()).isEqualTo(200);
        expectSaved("새이름", "https://img/old.png");
    }

    @Test
    void publishesProfileChangedWithoutPersonalData() {
        patch(me, form("새이름", null));
        patch(me, form(null, png(100)));

        List<MapRecord<String, Object, Object>> records = awaitEvents(2);
        for (int i = 0; i < 2; i++) {
            var fields = records.get(i).getValue();
            assertThat(fields).containsEntry("eventType", "ProfileChanged").containsEntry("aggregateType", "User")
                    .containsEntry("aggregateId", me).containsEntry("aggregateRevision", String.valueOf(i + 1));
            JsonNode payload = json.readTree((String) fields.get("payload"));
            assertThat(payload.propertyNames()).containsExactlyInAnyOrder("userId", "changedAt");
            assertThat(payload.get("userId").asString()).isEqualTo(me);
            assertThat(Instant.parse(payload.get("changedAt").asString()))
                    .isBetween(Instant.now().minusSeconds(60), Instant.now());
        }
    }

    @Test
    void nothingChangedIsRejected() {
        expectRejected(patch(me, form(null, null)), 400, "NO_CHANGES");
        expectRejected(patch(me, form("내닉네임", null)), 400, "NO_CHANGES");
        // 파일을 고르지 않은 폼은 이름 없는 빈 파일을 보낸다
        expectRejected(patch(me, form("내닉네임", file("", new byte[0]))), 400, "NO_CHANGES");
    }

    @Test
    void sameNicknameWithNewImageChangesOnlyImage() {
        assertThat(patch(me, form("내닉네임", png(100))).status()).isEqualTo(200);
        expectSaved("내닉네임", "https://img/new.png");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "가", "가나다라마바사아자차카", "요리 왕", "ㅋㅋ"})
    void invalidNicknameIsRejectedBeforeUpload(String nickname) {
        expectRejected(patch(me, form(nickname, png(100))), 400, "INVALID_NICKNAME_FORMAT");
    }

    @Test
    void nicknameOfOtherOrWithdrawnUserIsRejectedBeforeUpload() {
        save("요리왕", null, UserStatus.ACTIVE);
        save("떠난사람", null, UserStatus.WITHDRAWN);

        expectRejected(patch(me, form("요리왕", png(100))), 409, "NICKNAME_DUPLICATED");
        expectRejected(patch(me, form("떠난사람", null)), 409, "NICKNAME_DUPLICATED");
    }

    @Test
    void fileThatIsNotPngOrJpegIsRejected() {
        expectRejected(patch(me, form("새이름", file("a.png", "<html></html>".getBytes()))), 400,
                "IMAGE_TYPE_NOT_ALLOWED");
        expectRejected(patch(me, form("새이름", file("a.png", new byte[0]))), 400, "IMAGE_TYPE_NOT_ALLOWED");
        expectRejected(patch(me, form("새이름", file("a.png", Arrays.copyOf(TestImages.png(), 40)))), 400,
                "IMAGE_TYPE_NOT_ALLOWED");
        expectRejected(patch(me, form("새이름", file("a.gif", "GIF89a....".getBytes()))), 400,
                "IMAGE_TYPE_NOT_ALLOWED");
    }

    @Test
    void imageUpToFiveMegabytesIsAccepted() {
        assertThat(patch(me, form("새이름", png(FIVE_MB))).status()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(ints = {FIVE_MB + 1, 2 * FIVE_MB, 3 * FIVE_MB})
    void largerImageIsRejected(int size) {
        expectRejected(patch(me, form("새이름", png(size))), 413, "IMAGE_TOO_LARGE");
    }

    @Test
    void storageFailureKeepsProfile() {
        storage.failing = true;
        expectRejected(patch(me, form("새이름", png(100))), 503, "SERVICE_UNAVAILABLE");
    }

    @Test
    void withdrawnUnknownOrAnonymousUserIsUnauthorized() {
        String withdrawn = save("떠난사람", null, UserStatus.WITHDRAWN);

        expectRejected(patch(withdrawn, form("새이름", png(100))), 401, "UNAUTHORIZED");
        expectRejected(patch(UUID.randomUUID().toString(), form("새이름", null)), 401, "UNAUTHORIZED");
        expectRejected(patch(null, form("새이름", null)), 401, "UNAUTHORIZED");
    }

    @Test
    void otherOrBrokenContentTypeIsRejected() {
        expectRejected(send(me, MediaType.APPLICATION_JSON, "{\"nickname\":\"새이름\"}"), 415, "UNSUPPORTED_MEDIA_TYPE");
        expectRejected(send(me, MediaType.parseMediaType("multipart/form-data"), "x"), 400, "VALIDATION_ERROR");
        MultiValueMap<String, Object> textAsImage = form("새이름", null);
        textAsImage.add("profileImage", "사진 아님");
        expectRejected(patch(me, textAsImage), 400, "VALIDATION_ERROR");
    }

    @Test
    void onlyOneUserGetsNicknameRequestedAtTheSameTime() throws Exception {
        String other = save("다른사람", null, UserStatus.ACTIVE);

        assertThat(patchTogether(List.of(me, other), "새이름")).containsExactlyInAnyOrder(200, 409);
        assertThat(outboxCount()).isEqualTo(1);
    }

    @Test
    void simultaneousChangesOfOneUserGetDifferentRevisions() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        run(List.of(
                () -> { barrier.await(); return patch(me, form("새이름", null)).status(); },
                () -> { barrier.await(); return patch(me, form(null, png(100))).status(); }));

        expectSaved("새이름", "https://img/new.png");
        assertThat(jdbc.queryForList("SELECT aggregate_revision FROM outbox_event", Long.class))
                .containsExactlyInAnyOrder(1L, 2L);
    }

    /** 저장하기를 두 번 눌러도 내가 방금 저장한 닉네임을 중복이라고 답하지 않는다. */
    @RepeatedTest(10)
    void sameChangeSentTwiceIsNotDuplicated() throws Exception {
        assertThat(patchTogether(List.of(me, me), "새이름")).contains(200).allMatch(status -> status != 409);
        assertThat(outboxCount()).isEqualTo(1);
    }

    @Test
    void uploadedImageHasNoMetadata() {
        patch(me, form(null, png(1000)));
        assertThat(storage.lastContent).isEqualTo(TestImages.png());
    }

    private List<Integer> patchTogether(List<String> userIds, String nickname) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(userIds.size());
        return run(userIds.stream().<Callable<Integer>>map(id -> () -> {
            barrier.await();
            return patch(id, form(nickname, null)).status();
        }).toList());
    }

    private static List<Integer> run(List<Callable<Integer>> tasks) throws Exception {
        var executor = Executors.newFixedThreadPool(tasks.size());
        try {
            List<Integer> results = new ArrayList<>();
            for (var future : executor.invokeAll(tasks)) {
                results.add(future.get());
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private void expectSaved(String nickname, String imageUrl) {
        UserAccount user = users.findById(me).orElseThrow();
        assertThat(user.getNickname()).isEqualTo(nickname);
        assertThat(user.getProfileImageUrl()).isEqualTo(imageUrl);
    }

    /** 거절하면 프로필·저장소·이벤트가 모두 그대로여야 한다. */
    private void expectRejected(Response response, int status, String code) {
        assertThat(response.status()).isEqualTo(status);
        assertThat(response.body().get("success").asBoolean()).isFalse();
        assertThat(response.body().at("/error/code").asString()).isEqualTo(code);
        expectSaved("내닉네임", "https://img/old.png");
        assertThat(storage.uploads).isEmpty();
        assertThat(storage.deletes).isEmpty();
        assertThat(outboxCount()).isZero();
    }

    private int outboxCount() {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_event", Integer.class);
    }

    private List<MapRecord<String, Object, Object>> awaitEvents(int count) {
        await().atMost(Duration.ofSeconds(10)).until(() -> redis.opsForStream().size(STREAM) == count);
        return redis.opsForStream().range(STREAM, Range.unbounded());
    }

    private Response patch(String userId, MultiValueMap<String, Object> form) {
        return send(userId, MediaType.MULTIPART_FORM_DATA, form);
    }

    private Response send(String userId, MediaType contentType, Object body) {
        return RestClient.builder().requestFactory(new JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + port).build()
                .patch().uri("/api/v1/users/me")
                .headers(headers -> {
                    if (userId != null) {
                        headers.set("X-User-Id", userId);
                    }
                })
                .contentType(contentType).body(body)
                .exchange((request, response) ->
                        new Response(response.getStatusCode().value(), json.readTree(response.getBody())));
    }

    private static MultiValueMap<String, Object> form(String nickname, ByteArrayResource image) {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        if (nickname != null) {
            form.add("nickname", nickname);
        }
        if (image != null) {
            form.add("profileImage", image);
        }
        if (form.isEmpty()) {
            form.add("other", "x"); // 빈 multipart는 보낼 수 없어 쓰지 않는 필드를 넣는다
        }
        return form;
    }

    private static ByteArrayResource png(int size) {
        return file("photo.txt", TestImages.png(size));
    }

    private static ByteArrayResource file(String name, byte[] content) {
        return new ByteArrayResource(Arrays.copyOf(content, content.length)) {
            @Override
            public String getFilename() {
                return name;
            }
        };
    }

    private String save(String nickname, String imageUrl, UserStatus status) {
        UserAccount user = new UserAccount(nickname);
        ReflectionTestUtils.setField(user, "profileImageUrl", imageUrl);
        ReflectionTestUtils.setField(user, "status", status);
        users.save(user);
        socialAccounts.save(new SocialAccount(user, OAuthProvider.GOOGLE, "sub-" + user.getUserId()));
        return user.getUserId();
    }

    private record Response(int status, JsonNode body) {
    }

    static class FakeStorage implements ProfileImageStorage {

        final List<ProfileImageType> uploads = new ArrayList<>();
        final List<String> deletes = new ArrayList<>();
        volatile Runnable duringUpload = () -> { };
        volatile boolean failing;
        volatile byte[] lastContent;

        @Override
        public synchronized String upload(byte[] content, ProfileImageType type) {
            if (failing) {
                throw new BusinessException(CommonErrorCode.SERVICE_UNAVAILABLE);
            }
            uploads.add(type);
            lastContent = content;
            duringUpload.run();
            return "https://img/new." + type.extension();
        }

        @Override
        public synchronized boolean delete(String imageUrl) {
            deletes.add(imageUrl);
            return true;
        }
    }

    @TestConfiguration
    static class FakeStorageConfig {

        @Bean
        @Primary
        FakeStorage fakeStorage() {
            return new FakeStorage();
        }
    }
}
