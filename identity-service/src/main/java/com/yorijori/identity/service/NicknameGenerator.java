package com.yorijori.identity.service;

import com.yorijori.identity.config.AuthProperties;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.function.Predicate;
import org.springframework.stereotype.Component;

/** API-ID-001에 적힌 기본 닉네임 규칙입니다. */
@Component
public class NicknameGenerator {

    private static final int MIN_LENGTH = 2;
    private static final int MAX_LENGTH = 10;
    private static final String DEFAULT_NAME = "요리사";

    private final SecureRandom random = new SecureRandom();
    private final int suffixDigits;
    private final int maxAttempts;

    public NicknameGenerator(AuthProperties properties) {
        this.suffixDigits = properties.nickname().suffixDigits();
        this.maxAttempts = properties.nickname().maxAttempts();
    }

    public String generate(String name, Predicate<String> isTaken) {
        String base = sanitize(name);
        if (base.length() < MIN_LENGTH) {
            base = DEFAULT_NAME;
        } else if (!isTaken.test(base)) {
            return base;
        }
        for (int i = 0; i < maxAttempts; i++) {
            String candidate = withRandomSuffix(base);
            if (!isTaken.test(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("사용 가능한 기본 닉네임을 만들지 못했습니다.");
    }

    private String sanitize(String name) {
        if (name == null) {
            return "";
        }
        String cleaned = Normalizer.normalize(name, Normalizer.Form.NFC).replaceAll("[^가-힣a-zA-Z0-9]", "");
        return truncate(cleaned, MAX_LENGTH);
    }

    private String withRandomSuffix(String base) {
        StringBuilder suffix = new StringBuilder();
        for (int i = 0; i < suffixDigits; i++) {
            suffix.append(random.nextInt(10));
        }
        return truncate(base, MAX_LENGTH - suffixDigits) + suffix;
    }

    private static String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
