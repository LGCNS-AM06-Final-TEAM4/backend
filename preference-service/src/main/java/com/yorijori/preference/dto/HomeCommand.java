package com.yorijori.preference.dto;

import static com.yorijori.preference.exception.SwipeErrorCode.*;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

public interface HomeCommand {
    String commandId();

    default void validate() {
        require(commandId() != null && UUID.fromString(commandId()).toString().equalsIgnoreCase(commandId()));
    }

    record Scope(String commandId, String sessionId, String scopeGeneration, String epoch,
                 String expectedAuthorityRevision, String mode, String categoryId, String view,
                 String anchorProductId, String snapshotVersion, Boolean restart, Boolean takeover) implements HomeCommand {
        public void validate() {
            HomeCommand.super.validate();
            require("POPULAR".equals(mode) || "PERSONAL".equals(mode));
            require(view == null || Set.of("CARD", "LIST").contains(view));
            if ("PERSONAL".equals(mode) && categoryId != null) throw new BusinessException(PERSONAL_REQUIRES_ALL_CATEGORY);
            require(categoryId == null || id(categoryId) && !"ALL".equals(categoryId));
            if (sessionId == null) {
                require(scopeGeneration == null && epoch == null && expectedAuthorityRevision == null
                        && anchorProductId == null && restart == null && takeover == null);
            } else {
                require(id(sessionId) && number(scopeGeneration) && number(epoch) && number(expectedAuthorityRevision));
            }
            require((anchorProductId == null) == (snapshotVersion == null));
            if (anchorProductId != null) require(id(anchorProductId) && number(snapshotVersion)
                    && !Boolean.TRUE.equals(restart) && "POPULAR".equals(mode) && !list());
        }
        public boolean list() { return "POPULAR".equals(mode) && "LIST".equals(view); }
        public String key() { return categoryId == null ? "ALL" : categoryId; }
    }

    record Impression(String commandId, String sessionId, String scopeGeneration, String epoch,
                      String cardToken, String clientVisibleAt) implements HomeCommand {
        public void validate() {
            HomeCommand.super.validate();
            require(id(sessionId) && number(scopeGeneration) && number(epoch) && id(cardToken));
            require(clientVisibleAt != null && clientVisibleAt.endsWith("Z"));
            Instant.parse(clientVisibleAt);
        }
    }

    record Guide(String commandId, String claimToken, String action) implements HomeCommand {
        public void validate() {
            HomeCommand.super.validate();
            if (!id(claimToken)) throw new BusinessException(CLAIM_REQUIRED);
        }
    }

    record Cards(String sessionId, String scopeGeneration, String cursor, Integer size) {
        public static final int MAX_SIZE = 20;

        public void validate() {
            require(id(sessionId) && number(scopeGeneration));
            require(cursor == null || id(cursor));
            require(size == null || size >= 1 && size <= MAX_SIZE);
        }

        public int limit() { return size == null ? 10 : size; }
    }

    record Products(String sessionId, String scopeGeneration, String epoch, String snapshotVersion,
                    String categoryId, String anchorProductId, String cursor, Boolean restart, Integer size) {
        public void validate() {
            require(id(sessionId) && number(scopeGeneration) && number(epoch) && number(snapshotVersion));
            require(categoryId == null || id(categoryId));
            require((anchorProductId == null ? 0 : 1) + (cursor == null ? 0 : 1) + (Boolean.TRUE.equals(restart) ? 1 : 0) == 1);
            require(anchorProductId == null || id(anchorProductId));
            require(cursor == null || !cursor.isBlank() && cursor.length() <= 512);
            require(size == null || size >= 1 && size <= 100);
        }
    }

    private static boolean number(String s) {
        return s != null && s.matches("0|[1-9][0-9]{0,18}") && Long.parseLong(s) >= 0;
    }

    private static boolean id(String s) {
        return s != null && !s.isBlank() && s.length() <= 64 && s.indexOf(0) < 0;
    }

    private static void require(boolean ok) {
        if (!ok) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
    }
}
