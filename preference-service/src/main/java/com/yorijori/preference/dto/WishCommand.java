package com.yorijori.preference.dto;

import static com.yorijori.preference.exception.WishErrorCode.*;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.util.HashSet;
import java.util.Base64;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

public record WishCommand(String key, long epoch, Operation operation, List<Target> targets) {
    public enum Operation { WISH_ADD, WISH_REMOVE, WISH_BATCH_REMOVE }
    public record Selection(List<Target> targets) {}

    public record Target(String productId, String activeAddEventId, String wishlistRevision) {
        public String tag() {
            String id = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(activeAddEventId.getBytes(StandardCharsets.UTF_8));
            return "\"" + id + "." + wishlistRevision + "\"";
        }

        public static Target fromTag(String product, String tag) {
            if (tag == null || !tag.matches("\"[A-Za-z0-9_-]{1,342}[.][0-9]{1,19}\"")) {
                throw new BusinessException(INVALID_SELECTION);
            }
            int dot = tag.indexOf('.');
            try {
                String id = new String(Base64.getUrlDecoder().decode(tag.substring(1,dot)),StandardCharsets.UTF_8);
                Target target = new Target(product,id,tag.substring(dot+1,tag.length()-1));
                if (!target.tag().equals(tag)) throw new BusinessException(INVALID_SELECTION);
                return target;
            } catch (IllegalArgumentException e) {
                throw new BusinessException(INVALID_SELECTION);
            }
        }
    }

    public WishCommand {
        if (targets == null) throw new BusinessException(INVALID_SELECTION);
        if (targets.isEmpty()) throw new BusinessException(EMPTY_SELECTION);
        if (targets.size() > 100) throw new BusinessException(TOO_MANY_TARGETS);
        var seen = new HashSet<String>();
        for (var target : targets) {
            if (target == null || !validId(target.productId())) throw new BusinessException(INVALID_SELECTION);
            if (!seen.add(target.productId())) throw new BusinessException(DUPLICATE_TARGET);
            if (operation != Operation.WISH_ADD) {
                if (!validId(target.activeAddEventId()) || number(target.wishlistRevision()) < 0) {
                    throw new BusinessException(INVALID_SELECTION);
                }
            }
        }
        targets = List.copyOf(targets);
    }

    public static boolean validId(String id) {
        return id != null && !id.isBlank() && id.indexOf(0) < 0 && id.codePointCount(0,id.length()) <= 64;
    }

    public static long number(String value) {
        if (value == null || !value.matches("0|[1-9][0-9]{0,18}")) return -1;
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public static WishCommand create(String key, String epoch, Operation op, List<Target> targets) {
        if (key == null || !key.matches("(?i)[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}") || number(epoch) < 0) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        return new WishCommand(UUID.fromString(key).toString(),number(epoch),op,targets);
    }
}
