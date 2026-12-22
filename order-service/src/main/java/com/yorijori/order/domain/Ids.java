package com.yorijori.order.domain;

import java.security.SecureRandom;
import java.util.UUID;

/**
 * ID 만들기. DDL의 ID 컬럼은 모두 VARCHAR(64)다.
 * 형식: UUID 문자열 (API 공통 규격 12번). 버전 7(RFC 9562)을 써서 앞 48비트가 밀리초 시각이다.
 * 소문자 16진수 고정 길이라 문자열 순서 = 만든 순서이고, 같은 밀리초 안에서는 뒤 74비트를 1씩 올려 순서를 지킨다
 * (cart_item·order_line 등을 ID 순으로 읽으면 만든 순서가 된다).
 */
public final class Ids {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long RAND_A_MASK = 0xFFFL;               // 12비트
    private static final long RAND_B_MASK = 0x3FFF_FFFF_FFFF_FFFFL; // 62비트

    private static long lastMillis = -1;
    private static long lastRandA;
    private static long lastRandB;

    private Ids() {}

    public static String entry()     { return newId(); }
    public static String cartItem()  { return newId(); }
    public static String eventId()   { return UUID.randomUUID().toString(); }

    /** 사용자당 장바구니 1개를 PK로 보장한다. 새로 만드는 ID가 아니라 사용자마다 정해진 키다. */
    public static String cartId(String userId) {
        return "cart_" + userId;
    }

    /** 시각 순서로 정렬되는 UUID v7. */
    public static synchronized String newId() {
        long now = Math.max(System.currentTimeMillis(), lastMillis);
        if (now == lastMillis) {
            lastRandB = (lastRandB + 1) & RAND_B_MASK;
            if (lastRandB == 0) {
                lastRandA = (lastRandA + 1) & RAND_A_MASK;
                if (lastRandA == 0) {
                    now++; // 한 밀리초에 2^74개를 넘긴 경우 (실제로는 일어나지 않음)
                }
            }
        } else {
            lastRandA = RANDOM.nextLong() & RAND_A_MASK;
            lastRandB = RANDOM.nextLong() & RAND_B_MASK;
        }
        lastMillis = now;
        long msb = (now << 16) | 0x7000L | lastRandA;          // 48비트 시각 + 버전 7 + rand_a
        long lsb = 0x8000_0000_0000_0000L | lastRandB;          // variant 10 + rand_b
        return new UUID(msb, lsb).toString();
    }
}
