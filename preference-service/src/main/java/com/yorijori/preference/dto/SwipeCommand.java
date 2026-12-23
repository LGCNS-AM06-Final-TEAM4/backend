package com.yorijori.preference.dto;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;

public record SwipeCommand(String commandId, String sessionId, String scopeGeneration, String epoch,
                           String expectedAuthorityRevision, String cardToken, String productId,
                           Direction direction, SlotType slotType, Reason reason, List<String> semanticIds,
                           String pendingActionId, String safetyActionId) {
    public enum Operation { SWIPE, UNDO, FEEDBACK, ADVANCE }
    public enum Direction { LEFT, RIGHT, UP }
    public enum SlotType { PERSONAL, EXPLORE, POPULAR }
    public enum Reason {
        TOO_EXPENSIVE("비싸요"), JUST_DISLIKE("그냥 별로예요"), CANNOT_EAT("못 먹어요");

        public final String label;
        Reason(String label) { this.label = label; }
    }

    public void validate(Operation op) {
        require(commandId != null && UUID.fromString(commandId).toString().equalsIgnoreCase(commandId));
        require(id(sessionId) && number(scopeGeneration) && number(epoch) && number(expectedAuthorityRevision));
        require(op == Operation.ADVANCE ? cardToken == null : cardToken != null && !cardToken.isBlank());
        require(op == Operation.ADVANCE ? id(safetyActionId) : safetyActionId == null);
        require(op == Operation.UNDO ? id(pendingActionId) : pendingActionId == null);
        require(op == Operation.SWIPE || op == Operation.FEEDBACK ? id(productId) : productId == null);
        require(op == Operation.SWIPE ? direction != null : direction == null && slotType == null);
        require((op == Operation.FEEDBACK) == (reason != null));
        if (semanticIds != null) {
            require(reason == Reason.CANNOT_EAT && semanticIds.stream().allMatch(SwipeCommand::id)
                    && semanticIds.size() == new HashSet<>(semanticIds).size());
        }
    }

    private static boolean number(String s) {
        return s != null && s.matches("0|[1-9][0-9]{0,18}") && Long.parseLong(s) >= 0;
    }

    private static boolean id(String s) {
        return s != null && !s.isBlank() && s.length() <= 64 && s.indexOf(0) < 0;
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException();
    }

    public String type() {
        if (reason != null) return switch (reason) {
            case TOO_EXPENSIVE -> "PRICE_DISLIKE";
            case JUST_DISLIKE -> "GENERAL_MODAL";
            case CANNOT_EAT -> "CANNOT_EAT";
        };
        return switch (direction) {
            case LEFT -> "TASTE_DISLIKE";
            case RIGHT -> "LIKE";
            case UP -> "SKIP";
        };
    }
}
