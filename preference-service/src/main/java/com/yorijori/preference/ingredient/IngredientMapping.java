package com.yorijori.preference.ingredient;

import static com.yorijori.preference.domain.CatalogRelease.check;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 승인한 신구 재료 대응표 한 판. 불변이며 같은 입력에는 항상 같은 판정을 낸다.
 *
 * <p>파일 자체의 오류는 ValidationFailure로 전환 전체를 막고, 옮길 수 없는 제약은 해당 사용자의 미해결로만 남긴다.
 * 파일 형식과 연동 순서는 docs/WBS_2.4.11_재료대응표.md에 있다.
 */
public final class IngredientMapping {
    public static final String SCHEMA_VERSION = "ingredient-mapping-1";
    /** 등록한 판이 대상판과 같아 대응표 없이 유효한 제약의 근거. */
    public static final String SAME_RELEASE = "SAME_RELEASE";

    private static final Pattern RELEASE = Pattern.compile("ingredient-[0-9a-f]{64}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    /** 상품서비스 IngredientImportPlan이 받는 semantic_id 형식과 같다. */
    private static final Pattern SEMANTIC_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,29}");
    private static final JsonMapper JSON = JsonMapper.builder().enable(
            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    /** 제약의 등록 상태. 판정은 상태를 바꾸지 않는다. */
    public enum State { DIRECT, CONFIRMED, PENDING, STAGED_SAFETY }

    public enum Outcome {
        /** 새 적용 기록이 필요하다. */
        APPLY,
        /** 기존 적용 기록이 그대로 유효하다. */
        UNCHANGED,
        /** 사용자 재확인이나 추가 승인이 필요하다. */
        UNRESOLVED
    }

    public enum Reason {
        ORIGIN_UNKNOWN, SOURCE_RELEASE_MISMATCH, SOURCE_ID_INACTIVE, TARGET_ID_INACTIVE, MAPPING_MISSING,
        NOT_CROSS_APPROVED, REVIEW_REJECTED, SPLIT, MEANING_CHANGED, REMOVED, EVIDENCE_CONFLICT,
        REVERSE_APPROVAL_REQUIRED
    }

    /** 재료 ID는 재료판과 함께여야 뜻이 정해진다. 등록 당시 판을 모르면 releaseVersion이 null이다. */
    public record Ref(String releaseVersion, String semanticId) {}

    /** 취향서비스가 원본과 따로 저장할 적용 기록. evidence는 대응표 파일의 SHA-256 또는 SAME_RELEASE다. */
    public record Applied(Ref source, Ref target, String evidence) {
        public Applied {
            Objects.requireNonNull(source);
            Objects.requireNonNull(target);
            Objects.requireNonNull(evidence);
        }
    }

    /**
     * @param original 등록 원본. 판정 뒤에도 그대로 돌려준다
     * @param current 현재 추천판에서 쓰는 적용 기록. 없으면 null
     */
    public record Constraint(String constraintId, State state, Ref original, Applied current) {
        public Constraint {
            Objects.requireNonNull(constraintId);
            Objects.requireNonNull(state);
            Objects.requireNonNull(original);
        }
    }

    /** UNRESOLVED면 applied가 null이고, 나머지는 reason이 null이다. */
    public record Decision(Constraint constraint, Outcome outcome, Applied applied, Reason reason) {}

    /** 사용자 한 명의 판정. 하나라도 미해결이면 일부 ID만 꺼내 쓸 수 없다. */
    public record UserResult(List<Decision> decisions) {
        public UserResult {
            decisions = List.copyOf(decisions);
        }

        public boolean ready() {
            return decisions.stream().noneMatch(decision -> decision.outcome() == Outcome.UNRESOLVED);
        }

        /** DIRECT와 CONFIRMED. 병합으로 같아진 ID는 하나만 남는다. */
        public Set<String> confirmedIds() {
            return ids(Set.of(State.DIRECT, State.CONFIRMED));
        }

        /** PENDING과 STAGED_SAFETY. 확정 전에도 즉시 제외할 대상이다. */
        public Set<String> temporaryIds() {
            return ids(Set.of(State.PENDING, State.STAGED_SAFETY));
        }

        private Set<String> ids(Set<State> states) {
            if (!ready()) {
                throw new IllegalStateException("unresolved ingredient constraint");
            }
            Set<String> ids = new TreeSet<>();
            for (var decision : decisions) {
                if (states.contains(decision.constraint().state())) {
                    ids.add(decision.applied().target().semanticId());
                }
            }
            return Set.copyOf(ids);
        }
    }

    private enum Relation { SAME_MEANING, MERGE, SPLIT, MEANING_CHANGED, REMOVED }

    private record Release(String version, Set<String> activeIds) {}

    /** targetId와 blocked 중 하나만 있다. */
    private record Rule(String targetId, Reason blocked) {}

    private final String mappingVersion;
    private final String sha256;
    private final Release source;
    private final Release target;
    private final Map<String, Rule> rules;

    private IngredientMapping(String mappingVersion, String sha256, Release source, Release target, Map<String, Rule> rules) {
        this.mappingVersion = mappingVersion;
        this.sha256 = sha256;
        this.source = source;
        this.target = target;
        this.rules = Map.copyOf(rules);
    }

    public static IngredientMapping load(Path file, String approvedSha256) {
        byte[] bytes = null;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException e) {
            check(false, "ingredient mapping file: " + e.getClass().getSimpleName());
        }
        return parse(bytes, approvedSha256);
    }

    /** 승인한 해시와 원문 바이트가 같을 때만 내용을 읽는다. */
    public static IngredientMapping parse(byte[] bytes, String approvedSha256) {
        check(approvedSha256 != null && SHA256.matcher(approvedSha256).matches(), "ingredient mapping approval");
        check(hash(bytes).equals(approvedSha256), "ingredient mapping hash");
        JsonNode root = null;
        try {
            root = JSON.readTree(bytes);
        } catch (JacksonException e) {
            check(false, "ingredient mapping format");
        }
        fields(root, Set.of("schemaVersion", "mappingVersion", "status", "source", "target", "entries"));
        check(SCHEMA_VERSION.equals(text(root, "schemaVersion")), "ingredient mapping schema");
        check("APPROVED".equals(text(root, "status")), "ingredient mapping not approved");
        var source = release(root.path("source"));
        var target = release(root.path("target"));
        check(!source.version().equals(target.version()), "ingredient mapping releases are the same");
        return new IngredientMapping(text(root, "mappingVersion"), approvedSha256, source, target,
                rules(root.path("entries"), source, target));
    }

    private static Release release(JsonNode node) {
        fields(node, Set.of("releaseVersion", "activeIds"));
        String version = text(node, "releaseVersion");
        check(RELEASE.matcher(version).matches(), "ingredient release version");
        var ids = ids(node.path("activeIds"));
        check(!ids.isEmpty(), "no active ingredient");
        return new Release(version, Set.copyOf(ids));
    }

    private static Map<String, Rule> rules(JsonNode entries, Release source, Release target) {
        check(entries.isArray(), "entries");
        Map<String, Rule> rules = new HashMap<>();
        Map<String, Integer> owners = new HashMap<>();
        for (var entry : entries) {
            if (convertible(relation(entry))) {
                ids(entry.path("targetIds")).forEach(id -> owners.merge(id, 1, Integer::sum));
            }
        }
        for (var entry : entries) {
            fields(entry, Set.of("sourceId", "targetIds", "relation", "evidence", "reviews"));
            String id = text(entry, "sourceId");
            var relation = relation(entry);
            var targets = ids(entry.path("targetIds"));
            text(entry, "evidence");
            check(source.activeIds().contains(id), "source ingredient " + id);
            check(target.activeIds().containsAll(targets), "target ingredient of " + id);
            check(switch (relation) {
                case SAME_MEANING, MERGE -> targets.size() == 1;
                case SPLIT -> targets.size() > 1;
                case MEANING_CHANGED -> true;
                case REMOVED -> targets.isEmpty();
            }, "target count of " + id);
            Reason review = review(entry.path("reviews"), id);
            Rule rule;
            if (convertible(relation)) {
                String targetId = targets.iterator().next();
                // 검수자가 병합인 줄 모르고 각각 승인한 행을 병합으로 쓰지 않는다.
                check((relation == Relation.MERGE) == (owners.get(targetId) > 1), "undeclared merge into " + targetId);
                rule = review == null ? new Rule(targetId, null) : new Rule(null, review);
            } else {
                rule = new Rule(null, Reason.valueOf(relation.name()));
            }
            check(rules.put(id, rule) == null, "duplicate source ingredient " + id);
        }
        return rules;
    }

    private static boolean convertible(Relation relation) {
        return relation == Relation.SAME_MEANING || relation == Relation.MERGE;
    }

    private static Relation relation(JsonNode entry) {
        String value = text(entry, "relation");
        for (var relation : Relation.values()) {
            if (relation.name().equals(value)) {
                return relation;
            }
        }
        check(false, "relation " + value);
        return null;
    }

    /** 서로 다른 두 명 이상이 모두 승인했으면 null. */
    private static Reason review(JsonNode reviews, String id) {
        check(reviews.isArray(), "reviews of " + id);
        Set<String> reviewers = new HashSet<>();
        boolean rejected = false;
        for (var review : reviews) {
            fields(review, Set.of("reviewer", "decision", "reviewedAt"));
            String reviewer = Normalizer.normalize(text(review, "reviewer"), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
            check(reviewers.add(reviewer), "duplicate reviewer of " + id);
            String decision = text(review, "decision");
            check(Set.of("APPROVED", "REJECTED").contains(decision), "review decision of " + id);
            rejected |= "REJECTED".equals(decision);
            try {
                Instant.parse(text(review, "reviewedAt"));
            } catch (DateTimeException e) {
                check(false, "review time of " + id);
            }
        }
        return rejected ? Reason.REVIEW_REJECTED : reviewers.size() < 2 ? Reason.NOT_CROSS_APPROVED : null;
    }

    private static void fields(JsonNode node, Set<String> allowed) {
        check(node.isObject() && allowed.containsAll(node.propertyNames()), "unknown or missing field");
    }

    private static String text(JsonNode node, String key) {
        var value = node.path(key);
        check(value.isString() && !value.asString().isBlank() && value.asString().equals(value.asString().strip()), key);
        return value.asString();
    }

    private static Set<String> ids(JsonNode array) {
        check(array.isArray(), "ingredient ids");
        Set<String> ids = new HashSet<>();
        for (var id : array) {
            check(id.isString() && SEMANTIC_ID.matcher(id.asString()).matches() && ids.add(id.asString()), "ingredient id");
        }
        return ids;
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public String mappingVersion() {
        return mappingVersion;
    }

    public String sha256() {
        return sha256;
    }

    public String sourceRelease() {
        return source.version();
    }

    public String targetRelease() {
        return target.version();
    }

    /** 자동으로 옮기지 않는 원천 ID와 이유. 전환 전 영향 조사에 쓴다. */
    public Map<String, Reason> blockedSourceIds() {
        Map<String, Reason> blocked = new HashMap<>();
        for (String id : source.activeIds()) {
            var rule = rules.get(id);
            if (rule == null || rule.blocked() != null) {
                blocked.put(id, rule == null ? Reason.MAPPING_MISSING : rule.blocked());
            }
        }
        return Map.copyOf(blocked);
    }

    /**
     * 수신한 추천판이 이 대응표의 대상판인지 확인한다. 다르면 전환 전체를 막는다.
     *
     * @param releaseVersion CAT-I05 manifest의 ingredientReleaseVersion
     * @param ingredientIds 추천판 상품들의 ingredientIds
     */
    public void verifyTarget(String releaseVersion, Collection<String> ingredientIds) {
        check(target.version().equals(releaseVersion), "ingredient release mismatch");
        check(target.activeIds().containsAll(ingredientIds), "inactive ingredient in release");
    }

    /** 원천판을 적용 중이거나 원천판으로 되돌릴 때 쓰는 같은 확인. */
    public void verifySource(String releaseVersion, Collection<String> ingredientIds) {
        check(source.version().equals(releaseVersion), "ingredient release mismatch");
        check(source.activeIds().containsAll(ingredientIds), "inactive ingredient in release");
    }

    /** 한 사용자의 활성 재료 제약 전부를 대상판으로 판정한다. 탈퇴자와 이전 세대 제약은 호출하는 쪽에서 뺀다. */
    public UserResult judge(Collection<Constraint> constraints) {
        return each(constraints, this::judge);
    }

    private Decision judge(Constraint constraint) {
        if (target.version().equals(constraint.original().releaseVersion())) {
            return settle(constraint, target, sameRelease(constraint.original()));
        }
        var current = constraint.current();
        // 이미 대상판이면 당시 근거로 다시 계산해 결과가 같은지 확인한다.
        Ref basis = current == null ? constraint.original()
                : target.version().equals(current.target().releaseVersion()) ? current.source() : current.target();
        Reason blocked = blocked(basis);
        return blocked != null ? unresolved(constraint, blocked)
                : settle(constraint, target, new Applied(basis,
                        new Ref(target.version(), rules.get(basis.semanticId()).targetId()), sha256));
    }

    /**
     * 대상판에서 원천판으로 되돌릴 때의 판정. 대응표를 뒤집어 추정하지 않는다.
     *
     * <p>원천판에서 쓰던 ID가 남아 있으면 그 ID로 돌아가고, 대상판에서 새로 등록한 제약은 따로 승인한 역방향 대응표가 있어야 한다.
     *
     * @param reverse 원천과 대상이 이 대응표와 정반대인 승인 대응표. 없으면 null
     */
    public UserResult rollback(Collection<Constraint> constraints, IngredientMapping reverse) {
        check(reverse == null || reverse.source.equals(target) && reverse.target.equals(source), "reverse mapping releases");
        return each(constraints, constraint -> rollback(constraint, reverse));
    }

    private Decision rollback(Constraint constraint, IngredientMapping reverse) {
        if (source.version().equals(constraint.original().releaseVersion())) {
            return settle(constraint, source, sameRelease(constraint.original()));
        }
        var current = constraint.current();
        if (current != null && source.version().equals(current.target().releaseVersion())) {
            return settle(constraint, source, current);
        }
        if (current != null && source.version().equals(current.source().releaseVersion())
                && target.version().equals(current.target().releaseVersion())) {
            var rule = rules.get(current.source().semanticId());
            boolean proven = rule != null && current.target().semanticId().equals(rule.targetId());
            return proven ? settle(constraint, source, new Applied(current.source(), current.source(), sha256))
                    : unresolved(constraint, Reason.EVIDENCE_CONFLICT);
        }
        if (reverse != null) {
            return reverse.judge(constraint);
        }
        Ref basis = current == null ? constraint.original() : current.target();
        return unresolved(constraint, basis.releaseVersion() == null ? Reason.ORIGIN_UNKNOWN
                : target.version().equals(basis.releaseVersion()) ? Reason.REVERSE_APPROVAL_REQUIRED
                        : Reason.SOURCE_RELEASE_MISMATCH);
    }

    private Reason blocked(Ref basis) {
        if (basis.releaseVersion() == null) {
            return Reason.ORIGIN_UNKNOWN;
        }
        if (!source.version().equals(basis.releaseVersion())) {
            return Reason.SOURCE_RELEASE_MISMATCH;
        }
        if (basis.semanticId() == null || !source.activeIds().contains(basis.semanticId())) {
            return Reason.SOURCE_ID_INACTIVE;
        }
        var rule = rules.get(basis.semanticId());
        return rule == null ? Reason.MAPPING_MISSING : rule.blocked();
    }

    /** 같은 판에 이미 적용한 기록이 있으면 결과가 같을 때만 그대로 두고, 다르면 덮어쓰지 않는다. */
    private static Decision settle(Constraint constraint, Release release, Applied candidate) {
        String id = candidate.target().semanticId();
        if (id == null || !release.activeIds().contains(id)) {
            return unresolved(constraint, Reason.TARGET_ID_INACTIVE);
        }
        var current = constraint.current();
        if (current == null || !release.version().equals(current.target().releaseVersion())) {
            return new Decision(constraint, Outcome.APPLY, candidate, null);
        }
        return current.target().equals(candidate.target()) ? new Decision(constraint, Outcome.UNCHANGED, current, null)
                : unresolved(constraint, Reason.EVIDENCE_CONFLICT);
    }

    private static Applied sameRelease(Ref ref) {
        return new Applied(ref, ref, SAME_RELEASE);
    }

    private static Decision unresolved(Constraint constraint, Reason reason) {
        return new Decision(constraint, Outcome.UNRESOLVED, null, reason);
    }

    private static UserResult each(Collection<Constraint> constraints, Function<Constraint, Decision> judge) {
        Set<String> seen = new HashSet<>();
        for (var constraint : constraints) {
            if (!seen.add(constraint.constraintId())) {
                throw new IllegalArgumentException("duplicate constraint");
            }
        }
        return new UserResult(constraints.stream().map(judge).toList());
    }
}
