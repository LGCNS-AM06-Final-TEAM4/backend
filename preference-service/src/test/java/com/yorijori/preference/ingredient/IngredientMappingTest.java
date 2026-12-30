package com.yorijori.preference.ingredient;

import static org.junit.jupiter.api.Assertions.*;

import com.yorijori.preference.domain.CatalogRelease.ValidationFailure;
import com.yorijori.preference.ingredient.IngredientMapping.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** 모든 재료와 승인은 합성 값이다. 실제 재료 후보를 쓰지 않는다. */
class IngredientMappingTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String D0 = "ingredient-" + "0".repeat(64);
    private static final String D1 = "ingredient-" + "1".repeat(64);
    private static final String D2 = "ingredient-" + "2".repeat(64);
    private static final String D3 = "ingredient-" + "3".repeat(64);

    @TempDir Path dir;

    private static ObjectNode file(String from, List<String> fromIds, String to, List<String> toIds) {
        var root = JSON.createObjectNode().put("schemaVersion", "ingredient-mapping-1")
                .put("mappingVersion", "synthetic-1").put("status", "APPROVED");
        root.set("source", JSON.valueToTree(Map.of("releaseVersion", from, "activeIds", fromIds)));
        root.set("target", JSON.valueToTree(Map.of("releaseVersion", to, "activeIds", toIds)));
        root.putArray("entries");
        return root;
    }

    private static ObjectNode entry(ObjectNode root, String relation, String source, String... targets) {
        var entry = ((ArrayNode) root.get("entries")).addObject().put("sourceId", source)
                .put("relation", relation).put("evidence", "합성 근거");
        entry.set("targetIds", JSON.valueToTree(targets));
        entry.putArray("reviews");
        review(entry, "검수자A", "APPROVED");
        review(entry, "검수자B", "APPROVED");
        return entry;
    }

    private static void review(ObjectNode entry, String reviewer, String decision) {
        ((ArrayNode) entry.get("reviews")).addObject().put("reviewer", reviewer).put("decision", decision)
                .put("reviewedAt", "2026-12-29T00:00:00Z");
    }

    /** KEEP 유지, OLD→NEW 변경, MA·MB→M 병합, 나머지는 옮길 수 없는 경우. */
    private static ObjectNode standard() {
        var root = file(D1, List.of("KEEP", "OLD", "MA", "MB", "SP", "CH", "RM", "ONE", "NO", "MISS"),
                D2, List.of("KEEP", "NEW", "M", "S1", "S2", "CH", "ONE", "NO", "MISS", "ADDED"));
        entry(root, "SAME_MEANING", "KEEP", "KEEP");
        entry(root, "SAME_MEANING", "OLD", "NEW");
        entry(root, "MERGE", "MA", "M");
        entry(root, "MERGE", "MB", "M");
        entry(root, "SPLIT", "SP", "S1", "S2");
        entry(root, "MEANING_CHANGED", "CH", "CH");
        entry(root, "REMOVED", "RM");
        ((ArrayNode) entry(root, "SAME_MEANING", "ONE", "ONE").get("reviews")).remove(1);
        review(entry(root, "SAME_MEANING", "NO", "NO"), "검수자C", "REJECTED");
        return root;
    }

    private static byte[] bytes(ObjectNode root) {
        return JSON.writeValueAsBytes(root);
    }

    private static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static IngredientMapping mapping(ObjectNode root) {
        return IngredientMapping.parse(bytes(root), sha(bytes(root)));
    }

    private static Constraint direct(String id, String release, String ingredient) {
        return new Constraint(id, State.DIRECT, new Ref(release, ingredient), null);
    }

    private static Constraint next(Decision decision) {
        var constraint = decision.constraint();
        return new Constraint(constraint.constraintId(), constraint.state(), constraint.original(), decision.applied());
    }

    private static Decision only(UserResult result) {
        assertEquals(1, result.decisions().size());
        return result.decisions().get(0);
    }

    private static void assertReason(Reason reason, UserResult result) {
        var decision = only(result);
        assertEquals(Outcome.UNRESOLVED, decision.outcome());
        assertEquals(reason, decision.reason());
        assertNull(decision.applied());
        assertFalse(result.ready());
        assertThrows(IllegalStateException.class, result::confirmedIds);
        assertThrows(IllegalStateException.class, result::temporaryIds);
    }

    /** 통합할 때의 호출 순서. 파일 검증 → 추천판 대조 → 사용자별 판정. */
    @Test void integrationExample() throws Exception {
        byte[] approved = bytes(standard());
        Path path = Files.write(dir.resolve("mapping.json"), approved);

        var mapping = IngredientMapping.load(path, sha(approved));
        mapping.verifyTarget(D2, Set.of("NEW", "M"));
        var user = mapping.judge(List.of(direct("c1", D1, "OLD"),
                new Constraint("c2", State.STAGED_SAFETY, new Ref(D1, "MA"), null)));
        var other = mapping.judge(List.of(direct("c3", D1, "SP")));

        assertTrue(user.ready());
        assertEquals(Set.of("NEW"), user.confirmedIds());
        assertEquals(Set.of("M"), user.temporaryIds());
        assertFalse(other.ready());
        assertTrue(mapping.judge(List.of()).ready());
    }

    @ParameterizedTest @EnumSource(State.class)
    void convertsApprovedIdsAndKeepsOriginal(State state) {
        var mapping = mapping(standard());
        for (var pair : Map.of("KEEP", "KEEP", "OLD", "NEW", "MA", "M").entrySet()) {
            var before = new Constraint("c", state, new Ref(D1, pair.getKey()), null);
            var decision = only(mapping.judge(List.of(before)));
            assertEquals(Outcome.APPLY, decision.outcome());
            assertSame(before, decision.constraint());
            assertEquals(new Applied(new Ref(D1, pair.getKey()), new Ref(D2, pair.getValue()), mapping.sha256()), decision.applied());
        }
    }

    @Test void mergeDeduplicatesPerStateButKeepsEveryDecision() {
        var result = mapping(standard()).judge(List.of(direct("c1", D1, "MA"), direct("c2", D1, "MB"),
                new Constraint("c3", State.PENDING, new Ref(D1, "MB"), null)));
        assertEquals(3, result.decisions().size());
        assertEquals(Set.of("M"), result.confirmedIds());
        assertEquals(Set.of("M"), result.temporaryIds());
    }

    @Test void neverGuesses() {
        var mapping = mapping(standard());
        var expected = Map.of("SP", Reason.SPLIT, "CH", Reason.MEANING_CHANGED, "RM", Reason.REMOVED,
                "ONE", Reason.NOT_CROSS_APPROVED, "NO", Reason.REVIEW_REJECTED, "MISS", Reason.MAPPING_MISSING);
        assertEquals(expected, mapping.blockedSourceIds());
        expected.forEach((id, reason) -> assertReason(reason, mapping.judge(List.of(direct("c", D1, id)))));
        assertReason(Reason.ORIGIN_UNKNOWN, mapping.judge(List.of(direct("c", null, "KEEP"))));
        assertReason(Reason.SOURCE_RELEASE_MISMATCH, mapping.judge(List.of(direct("c", D0, "KEEP"))));
        assertReason(Reason.SOURCE_ID_INACTIVE, mapping.judge(List.of(direct("c", D1, "ADDED"))));
        assertReason(Reason.SOURCE_ID_INACTIVE, mapping.judge(List.of(direct("c", D1, null))));
        // 하나만 미해결이어도 나머지 ID를 꺼내 쓸 수 없다.
        var mixed = mapping.judge(List.of(direct("c1", D1, "KEEP"), direct("c2", D1, "SP")));
        assertThrows(IllegalStateException.class, mixed::confirmedIds);
    }

    @Test void constraintRegisteredInTargetNeedsNoMapping() {
        var mapping = mapping(standard());
        var decision = only(mapping.judge(List.of(direct("c", D2, "ADDED"))));
        assertEquals(new Applied(new Ref(D2, "ADDED"), new Ref(D2, "ADDED"), IngredientMapping.SAME_RELEASE), decision.applied());
        assertEquals(Outcome.UNCHANGED, only(mapping.judge(List.of(next(decision)))).outcome());
        assertReason(Reason.TARGET_ID_INACTIVE, mapping.judge(List.of(direct("c", D2, "OLD"))));
        assertReason(Reason.TARGET_ID_INACTIVE, mapping.judge(List.of(direct("c", D2, null))));
    }

    @Test void repeatedAndRevisedMappingIsIdempotentButNeverOverwrites() {
        var first = mapping(standard());
        var applied = only(first.judge(List.of(direct("c", D1, "OLD"))));
        assertEquals(Outcome.UNCHANGED, only(first.judge(List.of(next(applied)))).outcome());

        // 누락을 채운 개정판: 이미 옮긴 제약은 첫 근거를 유지하고, 미해결이던 제약만 풀린다.
        var root = standard();
        entry(root, "SAME_MEANING", "MISS", "MISS");
        var revised = mapping(root);
        var kept = only(revised.judge(List.of(next(applied))));
        assertEquals(Outcome.UNCHANGED, kept.outcome());
        assertEquals(first.sha256(), kept.applied().evidence());
        assertEquals(Outcome.APPLY, only(revised.judge(List.of(direct("m", D1, "MISS")))).outcome());

        // 같은 대상판에서 결과가 달라지거나 승인이 빠지면 덮어쓰지 않는다.
        var changed = standard();
        ((ObjectNode) changed.at("/entries/1")).putArray("targetIds").add("ADDED");
        assertReason(Reason.EVIDENCE_CONFLICT, mapping(changed).judge(List.of(next(applied))));
        var split = standard();
        ((ObjectNode) split.at("/entries/1")).put("relation", "SPLIT").putArray("targetIds").add("S1").add("S2");
        assertReason(Reason.SPLIT, mapping(split).judge(List.of(next(applied))));
    }

    @Test void chainsFromCurrentReleaseAndRollsBackToIt() {
        var toD2 = mapping(standard());
        var root = file(D2, List.of("NEW", "ADDED"), D3, List.of("LAST"));
        entry(root, "SAME_MEANING", "NEW", "LAST");
        var toD3 = mapping(root);

        var atD2 = next(only(toD2.judge(List.of(direct("c", D1, "OLD")))));
        var atD3 = next(only(toD3.judge(List.of(atD2))));
        assertEquals(new Applied(new Ref(D2, "NEW"), new Ref(D3, "LAST"), toD3.sha256()), atD3.current());
        assertEquals(new Ref(D1, "OLD"), atD3.original());
        assertEquals(Outcome.UNCHANGED, only(toD3.judge(List.of(atD3))).outcome());

        var back = next(only(toD3.rollback(List.of(atD3), null)));
        assertEquals(new Ref(D2, "NEW"), back.current().target());
        assertEquals(Outcome.UNCHANGED, only(toD3.rollback(List.of(back), null)).outcome());
        assertEquals(atD3, next(only(toD3.judge(List.of(back)))));

        var forged = new Constraint("c", State.DIRECT, new Ref(D1, "OLD"),
                new Applied(new Ref(D2, "ADDED"), new Ref(D3, "LAST"), toD3.sha256()));
        assertReason(Reason.EVIDENCE_CONFLICT, toD3.rollback(List.of(forged), null));
    }

    @Test void rollbackRestoresOriginalsButNeedsApprovalForNewOnes() {
        var forward = mapping(standard());
        for (String id : List.of("MA", "MB")) {
            var moved = next(only(forward.judge(List.of(direct("c", D1, id)))));
            var restored = only(forward.rollback(List.of(moved), null));
            assertEquals(new Ref(D1, id), restored.applied().target());
            assertEquals(Outcome.UNCHANGED, only(forward.rollback(List.of(next(restored)), null)).outcome());
        }
        // 전환 때 미해결이던 제약도 원천판에서는 다시 유효하다.
        assertTrue(forward.rollback(List.of(direct("c", D1, "SP")), null).ready());

        // 정방향에 NEW가 있어도 뒤집어 쓰지 않는다.
        var added = direct("n", D2, "NEW");
        assertReason(Reason.REVERSE_APPROVAL_REQUIRED, forward.rollback(List.of(added), null));
        assertReason(Reason.ORIGIN_UNKNOWN, forward.rollback(List.of(direct("n", null, "NEW")), null));
        assertReason(Reason.SOURCE_RELEASE_MISMATCH, forward.rollback(List.of(direct("n", D0, "NEW")), null));

        var root = standard();
        var source = root.get("source");
        root.set("source", root.get("target"));
        root.set("target", source);
        root.putArray("entries");
        entry(root, "SAME_MEANING", "NEW", "OLD");
        var reverse = mapping(root);
        assertEquals(Set.of("OLD"), forward.rollback(List.of(added), reverse).confirmedIds());
        assertReason(Reason.MAPPING_MISSING, forward.rollback(List.of(direct("n", D2, "M")), reverse));
        assertThrows(ValidationFailure.class, () -> forward.rollback(List.of(added), forward));
    }

    @Test void verifiesReceivedRelease() {
        var mapping = mapping(standard());
        mapping.verifyTarget(D2, List.of("NEW", "ADDED"));
        assertThrows(ValidationFailure.class, () -> mapping.verifyTarget(D1, List.of()));
        assertThrows(ValidationFailure.class, () -> mapping.verifyTarget(null, List.of()));
        assertThrows(ValidationFailure.class, () -> mapping.verifyTarget(D2, List.of("OLD")));
    }

    @Test void rejectsDuplicateConstraint() {
        var twice = List.of(direct("c", D1, "KEEP"), direct("c", D1, "OLD"));
        assertThrows(IllegalArgumentException.class, () -> mapping(standard()).judge(twice));
    }

    @Test void requiresApprovedHashAndReadableFile() {
        byte[] bytes = bytes(standard());
        for (String digest : Arrays.asList(null, "", "0".repeat(64), sha(bytes).toUpperCase(java.util.Locale.ROOT))) {
            assertThrows(ValidationFailure.class, () -> IngredientMapping.parse(bytes, digest));
        }
        assertThrows(ValidationFailure.class, () -> IngredientMapping.load(dir.resolve("none.json"), sha(bytes)));
    }

    @ParameterizedTest @ValueSource(strings = {"", "[]", "{", "null", "{\"a\":1,\"a\":2}", "{} {}"})
    void rejectsMalformedJson(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        assertThrows(ValidationFailure.class, () -> IngredientMapping.parse(bytes, sha(bytes)));
    }

    @Test void rejectsWholeFileOnIntegrityError() {
        List<Consumer<ObjectNode>> breaks = List.of(
                root -> root.put("schemaVersion", "ingredient-mapping-2"),
                root -> root.put("status", "DRAFT"),
                root -> root.put("mappingVersion", " "),
                root -> root.put("typo", "x"),
                root -> root.remove("entries"),
                root -> root.remove("source"),
                root -> ((ObjectNode) root.get("target")).put("releaseVersion", D1),
                root -> ((ObjectNode) root.get("source")).put("releaseVersion", "integrated-numeric-v1.1.0"),
                root -> ((ObjectNode) root.get("target")).putArray("activeIds"),
                root -> ((ArrayNode) root.at("/source/activeIds")).add("KEEP"),
                root -> ((ArrayNode) root.at("/source/activeIds")).add(8110),
                root -> ((ArrayNode) root.at("/source/activeIds")).add("새우"),
                root -> entry(root, "SAME_MEANING", "OLD", "ADDED"),
                root -> entry(root, "SAME_MEANING", "UNKNOWN", "ADDED"),
                root -> entry(root, "SAME_MEANING", "MISS", "OLD"),
                root -> entry(root, "SAME_MEANING", "MISS", "NEW"),
                root -> entry(root, "SAME_MEANING", "MISS", "M"),
                root -> entry(root, "MERGE", "MISS", "ADDED"),
                root -> entry(root, "SAME_MEANING", "MISS", "MISS", "ADDED"),
                root -> entry(root, "SPLIT", "MISS", "MISS"),
                root -> entry(root, "REMOVED", "MISS", "MISS"),
                root -> entry(root, "SIMILAR", "MISS", "MISS"),
                root -> entry(root, "SAME_MEANING", "MISS", "MISS").remove("evidence"),
                root -> entry(root, "SAME_MEANING", "MISS", "MISS").remove("reviews"),
                root -> review(entry(root, "SAME_MEANING", "MISS", "MISS"), "검수자A", "APPROVED"),
                root -> review(entry(root, "SAME_MEANING", "MISS", "MISS"), "검수자a", "APPROVED"),
                root -> review(entry(root, "SAME_MEANING", "MISS", "MISS"), "검수자C", "MAYBE"),
                root -> ((ObjectNode) entry(root, "SAME_MEANING", "MISS", "MISS").at("/reviews/0")).put("reviewedAt", "어제"));
        for (int i = 0; i < breaks.size(); i++) {
            var root = standard();
            breaks.get(i).accept(root);
            assertThrows(ValidationFailure.class, () -> mapping(root), "case " + i);
        }
    }
}
