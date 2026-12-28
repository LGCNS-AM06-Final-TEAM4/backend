package com.yorijori.preference.service;

import java.util.List;
import tools.jackson.databind.node.ObjectNode;

/** 2.4.11~13에서 제공하는 검증 완료 판. 준비 중이면 Optional.empty(), 소진은 명시적으로만 전달한다. */
public interface HomeSupply {
    record Query(String user, String session, long epoch, long generation, long revision, long constraints,
                 String mode, String category, Long version, String anchor, String cursor, int limit,
                 long personalPosition, List<String> recentProducts, boolean list, List<String> reserved,
                 boolean continuation, String afterProduct) {
        public Query(String user, String session, long epoch, long generation, long revision, long constraints,
                     String mode, String category, Long version, String anchor, String cursor, int limit,
                     long personalPosition, List<String> recentProducts, boolean list) {
            this(user, session, epoch, generation, revision, constraints, mode, category, version, anchor, cursor,
                    limit, personalPosition, recentProducts, list, List.of(), false, null);
        }
    }
    record Batch(long version, String catalog, String policy, List<ObjectNode> cards, String nextCursor,
                 boolean exhausted) {}
    void verifyCurrent(Batch batch);
    java.util.Optional<Batch> load(Query query);
}
