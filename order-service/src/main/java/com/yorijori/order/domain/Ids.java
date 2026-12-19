package com.yorijori.order.domain;

import java.math.BigInteger;
import java.security.SecureRandom;

/**
 * ID 만들기. DDL의 ID 컬럼은 모두 VARCHAR(64)다.
 * 형식: {접두어}_{ULID 26자}. ULID는 앞 48비트가 밀리초 시각이라 만든 순서대로 정렬된다.
 * 같은 밀리초 안에서는 뒤 80비트를 1씩 올려 순서를 지킨다 (cart_item을 ID 순으로 읽으면 담은 순서가 된다).
 */
public final class Ids {

    private static final char[] CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private static long lastMillis = -1;
    private static BigInteger lastRandom = BigInteger.ZERO;

    private Ids() {}

    public static String entry()     { return next("ent"); }
    public static String cartItem()  { return next("ci"); }
    public static String eventId()   { return java.util.UUID.randomUUID().toString(); }

    /** 사용자당 장바구니 1개를 PK로 보장한다. */
    public static String cartId(String userId) {
        return "cart_" + userId;
    }

    public static synchronized String next(String prefix) {
        long now = Math.max(System.currentTimeMillis(), lastMillis);
        if (now == lastMillis) {
            lastRandom = lastRandom.add(BigInteger.ONE);
        } else {
            lastMillis = now;
            lastRandom = new BigInteger(80, RANDOM);
        }
        BigInteger value = BigInteger.valueOf(now).shiftLeft(80).or(lastRandom);
        char[] out = new char[26];
        for (int i = 25; i >= 0; i--) {
            out[i] = CROCKFORD[value.intValue() & 31];
            value = value.shiftRight(5);
        }
        return prefix + "_" + new String(out);
    }
}
