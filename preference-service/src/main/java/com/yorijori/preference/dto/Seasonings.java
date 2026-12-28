package com.yorijori.preference.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record Seasonings(List<Item> items, int totalCount) {
    public record Selection(List<String> pantryItemIds, List<String> customNames) {}
    public record Standard(String pantryItemId, String name, String category) {}
    public record Search(List<Standard> items) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Item(String pantryItemId, String name, String category, String entryId,
                       String mappingStatus, String dictionaryVersion) {}

    public record Versioned(Seasonings body, long revision, Long appliedRevision) {}
}
