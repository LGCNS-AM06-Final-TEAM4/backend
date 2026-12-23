package com.yorijori.catalog.service;

import com.yorijori.catalog.config.SearchProperties;
import com.yorijori.catalog.exception.SearchErrorCode;
import com.yorijori.catalog.repository.SearchRepository.Account;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class SearchTokens {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Base64.Encoder ENCODE = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODE = Base64.getUrlDecoder();
    private final SearchProperties properties;
    private final Clock clock;

    public SearchTokens(SearchProperties properties, Clock clock) { this.properties = properties; this.clock = clock; }

    public record Cursor(String userId, String lifecycleKey, UUID queryId, String requestHash, String snapshotHash,
            int offset, int size, boolean selectionEligible, long expiresAt) {}
    public record Selection(String userId, String lifecycleKey, String source, UUID queryId, List<String> productIds,
            long issuedAt, long expiresAt) {}

    public String cursor(Cursor cursor) { return sign("cursor", cursor); }
    public Cursor cursor(String value) { return read("cursor", value, Cursor.class); }
    public String selection(Selection selection) { return sign("selection", selection); }
    public Selection selection(String value) {
        Selection selection = read("selection", value, Selection.class);
        if (clock.instant().getEpochSecond() >= selection.expiresAt()) {
            throw new BusinessException(SearchErrorCode.SEARCH_QUERY_EXPIRED);
        }
        return selection;
    }

    // CAT-005가 같은 ETag 발급기를 사용해야 한다. 계정 수명·이력 revision을 모두 묶는다.
    public String historyTag(Account account) {
        return "\"" + ENCODE.encodeToString(mac(("history\n" + account.userId() + "\n" + account.lifecycleKey()
                + "\n" + account.revision()).getBytes(StandardCharsets.UTF_8))) + "\"";
    }

    public String fingerprint(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(value)));
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private String sign(String purpose, Object payload) {
        String body = purpose + "." + ENCODE.encodeToString(JSON.writeValueAsBytes(payload));
        return body + "." + ENCODE.encodeToString(mac(body.getBytes(StandardCharsets.UTF_8)));
    }

    private <T> T read(String purpose, String token, Class<T> type) {
        if (token == null || token.length() > 32768) { throw new BusinessException(CommonErrorCode.VALIDATION_ERROR); }
        try {
            String[] parts = token.split("\\.", -1);
            if (parts.length != 3 || !purpose.equals(parts[0])
                    || !MessageDigest.isEqual(mac((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8)), DECODE.decode(parts[2]))) {
                throw new IllegalArgumentException();
            }
            T result = JSON.readValue(DECODE.decode(parts[1]), type);
            if (result == null) { throw new IllegalArgumentException(); }
            return result;
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
    }

    private byte[] mac(byte[] payload) {
        byte[] key;
        try { key = Base64.getDecoder().decode(properties.tokenKey() == null ? "" : properties.tokenKey()); }
        catch (IllegalArgumentException e) { throw new BusinessException(SearchErrorCode.SEARCH_HISTORY_NOT_READY); }
        if (key.length < 32) { throw new BusinessException(SearchErrorCode.SEARCH_HISTORY_NOT_READY); }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(payload);
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
}
