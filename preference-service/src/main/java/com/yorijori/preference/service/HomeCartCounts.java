package com.yorijori.preference.service;

import java.time.Instant;
import java.util.Optional;

/** ORD-I01 연동 지점. 지연·오류·미확인은 빈 결과로 구분한다. */
public interface HomeCartCounts {
    class Unavailable extends RuntimeException {}
    record Counts(Integer addedCount, Integer currentCount) {}
    Optional<Counts> since(String user, Instant since);
}
