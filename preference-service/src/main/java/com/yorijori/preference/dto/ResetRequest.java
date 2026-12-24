package com.yorijori.preference.dto;

import java.util.UUID;

public record ResetRequest(String commandId, String expectedEpoch) {
    public ResetRequest {
        if (commandId == null || !UUID.fromString(commandId).toString().equalsIgnoreCase(commandId)
                || expectedEpoch == null || !expectedEpoch.matches("0|[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException();
        }
        commandId = UUID.fromString(commandId).toString();
        Long.parseLong(expectedEpoch);
    }
}
