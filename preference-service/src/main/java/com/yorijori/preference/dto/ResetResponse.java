package com.yorijori.preference.dto;

public record ResetResponse(String epoch, String personalizationMode, Unlock unlock) {
    public record Unlock(String status, int likeCount, int target) {}

    public static ResetResponse completed(long epoch) {
        return new ResetResponse(Long.toString(epoch), "OFF", new Unlock("LOCKED", 0, 10));
    }
}
