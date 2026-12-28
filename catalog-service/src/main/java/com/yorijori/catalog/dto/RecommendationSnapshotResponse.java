package com.yorijori.catalog.dto;

import java.util.List;
import tools.jackson.databind.JsonNode;

public sealed interface RecommendationSnapshotResponse {

    /** manifest와 items는 발행할 때 저장한 JSON을 그대로 준다. 받는 쪽이 같은 내용으로 해시를 다시 계산할 수 있어야 한다. */
    record Available(String status, String catalogVersion, JsonNode manifest, List<JsonNode> items, String nextCursor)
            implements RecommendationSnapshotResponse {}

    record Unchanged(String status, String catalogVersion, String manifestHash) implements RecommendationSnapshotResponse {}
}
