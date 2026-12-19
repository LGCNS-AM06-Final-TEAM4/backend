package com.yorijori.order.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;

/**
 * orders__command_receipt: 같은 Idempotency-Key 요청을 두 번 처리하지 않게 처음 응답을 보관한다.
 * PK (user_id, command_id). response_payload가 NOT NULL이라 "처리 중"은 여기에 남기지 않는다
 * (처리 중 = purchase_order.status PENDING).
 */
@Repository
public class CommandReceiptRepository {

    public record Receipt(String commandType, String requestHash, String responsePayload) {}

    private final JdbcClient jdbc;

    public CommandReceiptRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Receipt> find(String userId, String commandId) {
        return jdbc.sql("""
                        SELECT command_type, request_hash, response_payload::text AS payload
                          FROM orders__command_receipt
                         WHERE user_id = :userId AND command_id = :commandId
                        """)
                .param("userId", userId)
                .param("commandId", commandId)
                .query((rs, i) -> new Receipt(rs.getString("command_type"), rs.getString("request_hash"),
                        rs.getString("payload")))
                .optional();
    }

    public void insert(String userId, String commandId, String commandType, String requestHash, String responseJson) {
        jdbc.sql("""
                        INSERT INTO orders__command_receipt (user_id, command_id, command_type, request_hash, response_payload)
                        VALUES (:userId, :commandId, :type, :hash, CAST(:payload AS jsonb))
                        """)
                .param("userId", userId)
                .param("commandId", commandId)
                .param("type", commandType)
                .param("hash", requestHash)
                .param("payload", responseJson)
                .update();
    }

    /** request_hash = 키를 정렬한 요청 본문 JSON(공백 없음)의 SHA-256 16진수 64자. */
    public static String sha256(String canonicalJson) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonicalJson.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
