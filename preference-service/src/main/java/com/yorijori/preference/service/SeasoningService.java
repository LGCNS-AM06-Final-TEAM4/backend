package com.yorijori.preference.service;

import static com.yorijori.preference.exception.SeasoningErrorCode.DUPLICATE_SEASONING;
import static com.yorijori.preference.exception.SeasoningErrorCode.INVALID_SEASONING;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.dto.Seasonings;
import com.yorijori.preference.dto.Seasonings.Item;
import com.yorijori.preference.dto.Seasonings.Selection;
import com.yorijori.preference.dto.Seasonings.Versioned;
import com.yorijori.preference.exception.OnboardingErrorCode;
import com.yorijori.preference.repository.OnboardingRepository;
import com.yorijori.preference.repository.SeasoningRepository;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class SeasoningService {
    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");
    private static final Set<String> CATEGORIES = Set.of("BASIC", "PASTE", "POWDER_SAUCE");
    private final SeasoningRepository pantry;
    private final OnboardingRepository users;
    private final OnboardingService onboarding;

    static String normalize(String raw) {
        return SPACE.matcher(Normalizer.normalize(raw, Normalizer.Form.NFC)).replaceAll(" ").strip();
    }

    public Seasonings.Search search(String keyword, String category) {
        if (category != null && !CATEGORIES.contains(category)) throw new BusinessException(INVALID_SEASONING);
        String term = keyword == null ? "" : normalize(keyword);
        return new Seasonings.Search(pantry.standards(false).stream()
                .filter(s -> category == null || s.category().equals(category))
                .filter(s -> normalize(s.name()).contains(term)).toList());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Versioned get(String user) {
        checkAccount(user);
        return current(user, null);
    }

    private void checkAccount(String user) {
        if (users.withdrawn(user)) throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
    }

    private Versioned current(String user, Long applied) {
        var items = pantry.items(user);
        return new Versioned(new Seasonings(items, items.size()), pantry.revision(user), applied);
    }

    public Versioned replace(String user, UUID key, long version, Selection next) {
        if (next == null || next.pantryItemIds() == null || next.customNames() == null) {
            throw new BusinessException(INVALID_SEASONING);
        }
        String hash = OnboardingService.requestHash(List.of("PREF-032", version, next));
        return onboarding.write(() -> {
            long epoch = users.lockUser(user);
            checkAccount(user);
            var receipt = pantry.receipt(user, key);
            if (receipt.isPresent()) {
                var saved = receipt.get();
                if (!hash.equals(saved.hash()) || saved.applied() == null) {
                    throw new BusinessException(CommonErrorCode.COMMAND_PAYLOAD_MISMATCH);
                }
                return current(user, saved.applied());
            }
            if (pantry.revision(user) != version) throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
            apply(user, next);
            pantry.saveRevision(user, key, hash, epoch, version + 1);
            return current(user, version + 1);
        });
    }

    private void apply(String user, Selection next) {
        var activeNames = new HashMap<String, String>();
        var standardNames = new HashSet<String>();
        for (var standard : pantry.standards(true)) {
            String name = normalize(standard.name());
            activeNames.put(standard.pantryItemId(), name);
            standardNames.add(name);
        }
        var oldIds = new HashSet<String>();
        var oldCustom = new HashMap<String, Item>();
        for (var item : pantry.itemsForReplacement(user)) {
            if (item.entryId() == null) oldIds.add(item.pantryItemId());
            else oldCustom.put(normalize(item.name()), item);
        }

        var ids = new HashSet<String>();
        for (String id : next.pantryItemIds()) {
            if (!activeNames.containsKey(id)) throw new BusinessException(INVALID_SEASONING);
            if (!ids.add(id)) throw new BusinessException(DUPLICATE_SEASONING);
        }
        var custom = new LinkedHashMap<String, String>();
        for (String raw : next.customNames()) {
            String name = searchKey(raw);
            if (custom.put(name, raw) != null) throw new BusinessException(DUPLICATE_SEASONING);
            var existing = oldCustom.get(name);
            // 사후 검수로 두 경로가 겹치면 기존 보유는 유지하고 새 중복 선택만 막는다.
            if (existing == null && standardNames.contains(name)) {
                throw new BusinessException(DUPLICATE_SEASONING);
            }
            if (existing != null && ids.stream().anyMatch(id -> !oldIds.contains(id)
                    && (id.equals(existing.pantryItemId()) || name.equals(activeNames.get(id))))) {
                throw new BusinessException(DUPLICATE_SEASONING);
            }
        }

        if (ids.equals(oldIds) && custom.size() == oldCustom.size()
                && oldCustom.entrySet().stream().allMatch(e -> e.getValue().name().equals(custom.get(e.getKey())))) {
            throw new BusinessException(OnboardingErrorCode.NO_CHANGES);
        }
        for (String id : oldIds) if (!ids.contains(id)) pantry.setStandard(user, id, false);
        for (String id : ids) if (!oldIds.contains(id)) pantry.setStandard(user, id, true);
        for (var item : oldCustom.values()) {
            String raw = custom.remove(normalize(item.name()));
            if (raw == null) pantry.updateCustom(user, item.entryId(), item.name(), false);
            else if (!raw.equals(item.name())) pantry.updateCustom(user, item.entryId(), raw, true);
        }
        custom.forEach((name, raw) -> pantry.addCustom(user, raw, name));
    }

    static String searchKey(String raw) {
        if (raw == null || raw.indexOf('\0') >= 0 || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(raw)) {
            throw new BusinessException(INVALID_SEASONING);
        }
        String name = normalize(raw);
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 255) {
            throw new BusinessException(INVALID_SEASONING);
        }
        return name;
    }
}
