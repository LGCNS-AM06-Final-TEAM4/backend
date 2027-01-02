package com.yorijori.preference.service;

import static com.yorijori.preference.dto.SwipeCommand.Operation.*;
import static com.yorijori.preference.exception.SwipeErrorCode.*;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.dto.SwipeCommand;
import com.yorijori.preference.dto.SwipeCommand.Operation;
import com.yorijori.preference.dto.SwipeCommand.Reason;
import com.yorijori.preference.repository.CatalogReplicaRepository;
import com.yorijori.preference.repository.HomeRepository;
import com.yorijori.preference.repository.OnboardingRepository;
import com.yorijori.preference.repository.ProfileRepository;
import com.yorijori.preference.repository.SwipeRepository;
import com.yorijori.preference.repository.SwipeRepository.Action;
import com.yorijori.preference.repository.SwipeRepository.Result;
import com.yorijori.preference.repository.SwipeRepository.Session;
import com.yorijori.preference.repository.SwipeRepository.Slot;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@RequiredArgsConstructor
public class SwipeService {
    private final RecommendationQueue recommendations;
    private final OnboardingService transactions;
    private final OnboardingRepository users;
    private final SwipeRepository repository;
    private final ActivityService activity;
    private final HomeRepository home;
    private final ProfileRepository profiles;
    private final ProfileService profileService;
    private final CatalogIndex catalogIndex;
    private final CatalogReplicaRepository replicas;
    private final IngredientSettlement ingredients;
    private final JsonMapper json;

    @Value("${preference.home.approved-dictionary:}")
    private String dictionary;
    @Value("${preference.home.approved-safety-metadata:}")
    private String metadata;

    public Result execute(String user, Operation op, SwipeCommand c) {
        String hash = OnboardingService.requestHash(List.of(op, c));
        return transactions.write(() -> {
            if (!repository.claim(user, c.commandId())) throw new BusinessException(CommonErrorCode.COMMAND_IN_PROGRESS);
            long epoch = users.lockUser(user);
            if (users.withdrawn(user)) throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
            if (epoch != Long.parseLong(c.epoch())) throw new BusinessException(STALE_EPOCH);
            // 같은 세대의 성공 응답은 현재 슬롯·판이 바뀐 뒤에도 복구한다.
            var receipt = repository.receipt(user, c.commandId());
            if (receipt.isPresent()) {
                if (!receipt.get().hash().equals(hash)) throw new BusinessException(CommonErrorCode.COMMAND_PAYLOAD_MISMATCH);
                if (receipt.get().epoch() != epoch) throw new BusinessException(STALE_EPOCH);
                return receipt.get().response();
            }
            Session s = repository.session(user, c).orElseThrow(() -> new BusinessException(STALE_SCOPE));
            if (s.revision() != Long.parseLong(c.expectedAuthorityRevision())) throw new BusinessException(STALE_REVISION);
            return apply(s, op, c, hash);
        });
    }

    private Result apply(Session s, Operation op, SwipeCommand c, String hash) {
        Action staged = repository.action(s, "STAGED_SAFETY").orElse(null);
        if (op != ADVANCE && staged != null) throw new BusinessException(SAFETY_ADVANCE_REQUIRED);
        if (op == ADVANCE && (staged == null || !staged.id().equals(c.safetyActionId()))) throw new BusinessException(STALE_SCOPE);
        boolean left = staged != null && left(s, staged);
        Slot current = left ? null : current(s, c, staged);
        Action pending = repository.action(s, "PENDING").orElse(null);
        var profile = profiles.find(s.user()).orElseThrow(() -> new BusinessException(STALE_SCOPE));
        var safety = profileService.safety(profile, profiles.constraints(s.user(), s.epoch()));
        boolean exclude = c.reason() == Reason.CANNOT_EAT;
        if (op == SWIPE || op == FEEDBACK) requireEvidence(current);
        if (c.reason() == Reason.TOO_EXPENSIVE) requirePriceEvidence(current.exposure());
        List<String> invalidated = List.of();
        var body = json.createObjectNode().put("authorityRevision", Long.toString(s.revision() + 1));
        String id = staged == null ? UUID.randomUUID().toString() : staged.id();
        boolean confirmed = false;
        if (op == UNDO) {
            body.set("restoredCard", undo(s, c, pending, current, safety));
            body.putNull("pendingActionId").put("refetchRequired", true);
        } else {
            if (exclude) {
                replicas.holdCurrent();
                // 제약을 먼저 반영해야 다음 슬롯을 같은 트랜잭션에서 다시 심사할 수 있다.
                repository.insert(s, current, c, id, "STAGED_SAFETY", payload(s, current, c, null));
                exclude(s, current, c, id);
                ingredients.settle(s.user(), s.epoch());
                safety = profileService.safety(profile, profiles.constraints(s.user(), s.epoch()));
                invalidated = profiles.invalidateSlots(s.user(), safety.ready(), safety.codes(), safety.ingredients(), safety.products());
            }
            Slot next = left ? arrived(s, safety) : next(s, current, safety);
            if (next == null && !exclude) {
                // 재료 제약을 확인하지 못한 상태는 후보 소진이 아니다.
                if (!safety.ingredientReady()) throw new BusinessException(op == ADVANCE ? CARDS_NOT_READY : CARD_NOT_READY);
                if (!s.nav().path("refreshTail").asBoolean(false)
                        && (s.nav().path("exhausted").asBoolean(false)
                        || !s.nav().hasNonNull("nextSlotNo") && s.nav().path("tailExhausted").asBoolean(false)
                        && home.validExhaustion(s,profile.constraintVersion()))) {
                    throw new BusinessException(NO_NEXT_CARD);
                }
                throw new BusinessException(op == ADVANCE ? CARDS_NOT_READY : CARD_NOT_READY);
            }
            body.putNull("confirmedActionId");
            if (next == null) {
                body.put("actionStatus", "STAGED_SAFETY").put("safetyActionId", id).put("safetyApplied", true);
            } else {
                if (pending != null) {
                    repository.confirm(pending);
                    confirmed = true;
                    body.put("confirmedActionId", pending.id());
                }
                if (exclude || op == ADVANCE) repository.promote(id, next.no());
                else repository.insert(s, current, c, id, "PENDING", payload(s, current, c, next));
                if (!left) {
                    repository.move(s, current, next, false);
                    promoteNext(s,next,safety);
                }
                body.put("pendingActionId", id);
            }
            body.put("refetchRequired", exclude || op == ADVANCE || next.exposed()
                    || !s.nav().hasNonNull("nextSlotNo") || s.nav().path("refreshTail").asBoolean(false)
                    || confirmed && "PERSONAL".equals(s.mode()));
            if (op == ADVANCE) body.put("scopeGeneration", c.scopeGeneration());
            else {
                body.put("exhausted", false).set("invalidatedProductIds", json.valueToTree(invalidated));
                if (op == FEEDBACK) body.put("accepted", true).put("reasonLabel", c.reason().label);
                else body.put("snapshotVersion", Long.toString(s.snapshot()));
            }
        }
        long likes = s.likes() + (confirmed && "LIKE".equals(pending.type()) ? 1 : 0);
        boolean unlocked = s.unlocked() || likes >= 10;
        if (unlocked && !s.unlocked()) home.unlockGuides(s.user());
        if (op != ADVANCE) {
            body.putObject("unlock").put("likeCount", likes).put("target", 10)
                    .put("status", unlocked ? "UNLOCKED" : "LOCKED").put("unlockedNow", unlocked && !s.unlocked())
                    .put("firstUnlockModalPending", unlocked && s.guideEligible());
        }
        Result result = new Result(op == FEEDBACK ? 202 : 200, body);
        repository.finish(s, c, op, hash, result, confirmed, exclude, likes, unlocked);
        if (confirmed) activity.refresh(s.user());
        if (op == ADVANCE) {
            s.nav().remove("safetyActionId");
            home.navigate(s.id(),s.nav());
        }
        if (exclude || ((confirmed || op == UNDO) && "PERSONAL".equals(s.mode()))) {
            recommendations.changed(s.user(),exclude);
        } else if (!s.nav().hasNonNull("nextSlotNo") || s.nav().path("refreshTail").asBoolean(false)) {
            recommendations.request(s.user());
        }
        if (exclude) profiles.publishSafety(s.user(), safety.codes(), safety.retainedIngredients());
        return result;
    }

    /** 남은 카드가 없음이 현재 안전 판과 추천판으로 확인됐는지 본다. 안전 접수의 재계산 대기는 소진이 아니다. */
    boolean finished(Session s, long constraints) {
        var nav = s.nav();
        if (nav.hasNonNull("nextSlotNo") || nav.path("refreshTail").asBoolean(false)
                || !home.validExhaustion(s,constraints)) return false;
        if (nav.path("exhausted").asBoolean(false)) return true;
        // 선취 끝과 실제 탐색 끝은 다르다. 마지막 카드의 표시 수락까지 기다린다.
        return nav.path("tailExhausted").asBoolean(false)
                && repository.slot(s,nav.path("currentSlotNo").asInt(-1))
                .filter(slot -> assigned(s,slot,"CURRENT") && slot.exposed() && "EXPOSED".equals(slot.state()))
                .isPresent();
    }

    /** 소진된 안전 접수를 남긴 채 카드가 없는 다른 범위나 세션으로 옮겼는지 본다. 슬롯 번호는 세션에서 재사용하지 않는다. */
    boolean left(Session s, Action staged) {
        return !s.id().equals(staged.session()) || s.nav().path("currentSlotNo").asInt(-1)
                != staged.payload().at("/restoreContext/sourceSlotNo").asInt(-1);
    }

    /** 옮긴 범위에 나중에 공급된 첫 카드. 이미 현재 슬롯이므로 접수만 승격한다. */
    private Slot arrived(Session s, ProfileService.Safety safety) {
        return repository.slot(s, s.nav().path("currentSlotNo").asInt(-1))
                .filter(slot -> "FROZEN".equals(slot.state()) && assigned(s, slot, "CURRENT")
                        && "READY".equals(slot.context().path("gateEvidence").asString("")) && safe(slot, safety))
                .orElse(null);
    }

    private Slot current(Session s, SwipeCommand c, Action staged) {
        int no = s.nav().path("currentSlotNo").asInt(-1);
        Slot slot = repository.slot(s, no).orElseThrow(() -> new BusinessException(STALE_EXPOSURE));
        var ctx = slot.context();
        if (!assigned(s, slot, "CURRENT")) throw new BusinessException(STALE_EXPOSURE);
        if (staged != null) {
            if (!slot.product().equals(staged.product()) || no != staged.payload().at("/restoreContext/sourceSlotNo").asInt(-1))
                throw new BusinessException(STALE_EXPOSURE);
            return slot;
        }
        if (!c.cardToken().equals(ctx.path("cardToken").asString(""))
                || c.productId() != null && !c.productId().equals(slot.product())) throw new BusinessException(STALE_EXPOSURE);
        if (!slot.exposed() || !"EXPOSED".equals(slot.state()) || ctx.path("countedExposureId").asString("").isBlank()
                || !ctx.path("firstExposure").isObject()) throw new BusinessException(EXPOSURE_REQUIRED);
        return slot;
    }

    private void requireEvidence(Slot slot) {
        var exposure = slot.exposure();
        // 구형 슬롯은 같은 판의 상품 사본 또는 서버가 배정한 원래 카드만 사용한다.
        if (exposure.isEmpty()) {
            exposure = repository.exposureEvidence(slot.product(), slot.catalog())
                    .orElseGet(() -> originalCardEvidence(slot));
            slot.context().set("firstExposure", exposure);
        }
        if (!slot.catalog().equals(exposure.path("catalogVersion").asString(""))
                || exposure.path("dictionaryVersion").asString("").isBlank()
                || !exposure.path("attributeIds").isArray()) throw new BusinessException(STALE_EXPOSURE);
    }

    private void requirePriceEvidence(JsonNode evidence) {
        for (String field : List.of("departmentId", "productTypeId")) {
            var id = evidence.path(field);
            if (!id.isString() || id.asString().isBlank() || id.asString().length() > 64) {
                throw new BusinessException(STALE_EXPOSURE);
            }
        }
        var price = evidence.path("priceKrw");
        if (!price.isNumber() || price.decimalValue().signum() < 0
                || price.decimalValue().stripTrailingZeros().scale() > 0
                || price.decimalValue().compareTo(java.math.BigDecimal.valueOf(999_999_999_999L)) > 0) {
            throw new BusinessException(STALE_EXPOSURE);
        }
    }

    private ObjectNode originalCardEvidence(Slot slot) {
        var card = slot.context().path("card");
        // 추천판과 일치하는 사전이 남아 있는 경우에만 기존 카드의 재료 ID를 해석한다.
        if (!slot.versionChanged() || slot.dictionary() == null || !card.isObject()
                || !slot.product().equals(card.path("productId").asString(slot.product()))) {
            throw new BusinessException(STALE_EXPOSURE);
        }
        var evidence = json.createObjectNode().put("catalogVersion", slot.catalog())
                .put("dictionaryVersion", slot.dictionary()).put("source", "DELIVERED_CARD");
        evidence.putArray("attributeIds");
        var ids = evidence.putArray("ingredientIds");
        for (var ingredient : card.path("ingredients")) {
            if (ingredient.path("semanticId").isString()) ids.add(ingredient.path("semanticId").asString());
        }
        var price = card.path("discountPrice").isNumber() ? card.path("discountPrice") : card.path("price");
        if (price.isNumber()) evidence.set("priceKrw", price);
        // 다른 판의 현재 상품 분류는 섞지 않는다. 원래 카드에 남은 분류 쌍만 사용한다.
        if (card.path("departmentId").isString() && card.path("productTypeId").isString()) {
            evidence.set("departmentId", card.get("departmentId"));
            evidence.set("productTypeId", card.get("productTypeId"));
        }
        return evidence;
    }

    boolean assigned(Session s, Slot slot, String role) {
        var ctx = slot.context();
        String writer = s.nav().path("writerId").asString("");
        return !writer.isBlank() && writer.equals(ctx.path("writerId").asString(""))
                && ctx.path("assignmentGeneration").asLong(-1) == s.generation()
                && role.equals(ctx.path("frozenRole").asString(""))
                && !ctx.path("cardToken").asString("").isBlank()
                && !ctx.path("policyVersion").asString("").isBlank()
                && Set.of("PERSONAL", "EXPLORE", "POPULAR").contains(ctx.path("actualType").asString(""));
    }

    // 현재 카드가 이동한 뒤 바로 뒤의 한 장만 보호한다. 공백을 건너뛰지 않는다.
    private void promoteNext(Session s, Slot current, ProfileService.Safety safety) {
        int no = s.nav().path("nextSlotNo").asInt(-1);
        if (no < 0) return;
        var candidate = repository.slot(s,no).orElse(null);
        // 갱신 요청은 기존 판의 철회가 아니다. 같은 순서의 안전한 예약은 계속 승격한다.
        if (candidate != null && "PREPARING".equals(candidate.state())) return;
        if (candidate != null && "FROZEN".equals(candidate.state()) && assigned(s,candidate,"NEXT")
                && safe(candidate,safety)) return;
        if (candidate == null || !"READY".equals(candidate.state()) || !assigned(s,candidate,"MUTABLE")
                || !"READY".equals(candidate.context().path("gateEvidence").asString(""))
                || !safe(candidate,safety)) {
            // Undo 후 다시 이 카드로 복귀할 때도 차단된 연결을 복원하지 않는다.
            current.context().remove("nextSlotNo");
            repository.saveSlot(s,current,current.exposed() ? "EXPOSED" : "FROZEN");
            s.nav().putNull("nextSlotNo").put("tailExhausted",false);
            home.navigate(s.id(),s.nav());
            return;
        }
        candidate.context().put("frozenRole","NEXT");
        repository.saveSlot(s,candidate,"FROZEN");
    }

    private Slot next(Session s, Slot current, ProfileService.Safety safety) {
        int no = s.nav().path("nextSlotNo").asInt(-1);
        if (no < 0 || no == current.no()) return null;
        Slot next = repository.slot(s, no).orElse(null);
        if (next == null || current.product().equals(next.product()) || !"FROZEN".equals(next.state()) || !assigned(s, next, "NEXT")
                || !"READY".equals(next.context().path("gateEvidence").asString("")) || !safe(next, safety)) return null;
        if (next.exposed() && (s.nav().path("resumeSlotNo").asInt(-1) != no
                || !"RESUME".equals(next.context().path("presentationKind").asString("")))) return null;
        return next;
    }

    boolean safe(Slot slot, ProfileService.Safety safety) {
        return slot.eligible() && safeProduct(slot.product(), slot.dictionary(), slot.item(), safety);
    }

    boolean safeProduct(String product, String version, JsonNode item, ProfileService.Safety safety) {
        return catalogIndex.allows(item.path("catalogVersion").asString("")) && eligible(product,version,item,safety);
    }

    boolean eligible(String product, String version, JsonNode item, ProfileService.Safety safety) {
        return safety.ready() && !dictionary.isBlank() && dictionary.equals(version) && !metadata.isBlank()
                && metadata.equals(item.path("safetyMetadataVersion").asString(""))
                && product.equals(item.path("productId").asString(""))
                && item.path("recommendable").asBoolean(false) && "ON_SALE".equals(item.path("saleStatus").asString(""))
                && safety.verified(item)
                && !safety.products().contains(product) && clear(item.path("ingredientIds"), safety.ingredients())
                && clear(item.path("allergenIds"), safety.codes());
    }

    private boolean clear(JsonNode ids, Set<String> excluded) {
        if (!ids.isArray()) return false;
        for (var id : ids) if (!id.isString() || id.asString().isBlank() || excluded.contains(id.asString())) return false;
        return true;
    }

    private ObjectNode payload(Session s, Slot slot, SwipeCommand c, Slot next) {
        var data = json.createObjectNode().put("originContractVersion", 1)
                .put("inputSource", c.direction() == null ? "BUTTON_REASON" : "GESTURE")
                .put("slotType", slot.context().path("actualType").asString());
        if (c.direction() != null) data.put("gestureDirection", c.direction().name());
        else data.put("reason", c.reason().name());
        var restore = data.putObject("restoreContext").put("sourceSlotNo", slot.no())
                .put("sourceExposureId", slot.context().path("countedExposureId").asString())
                .put("sourceSnapshotId", slot.snapshot()).put("sessionId", s.id()).put("scopeGeneration", s.generation())
                .put("scopeKey", s.scope()).put("mode", s.mode());
        restore.set("sourceLogicalPosition", slot.context().get("logicalPosition"));
        if (next != null) restore.put("nextSlotNo", next.no());
        return data;
    }

    private void exclude(Session s, Slot slot, SwipeCommand c, String id) {
        if (c.semanticIds() == null || c.semanticIds().isEmpty()) {
            String name = slot.context().at("/card/name").asString("");
            repository.exclude(s, id, "PRODUCT", slot.product(), name.isBlank() ? slot.product() : name, null);
            return;
        }
        var evidence = slot.exposure();
        // 최초 노출에 남긴 재료판이 근거다. 필드가 없는 기존 노출은 그 추천판이 아직 적용 중일 때만 확인할 수 있다.
        String release = evidence.hasNonNull("ingredientReleaseVersion")
                ? evidence.get("ingredientReleaseVersion").asString() : slot.ingredientRelease();
        boolean fromCard = "DELIVERED_CARD".equals(evidence.path("source").asString(""));
        if (dictionary.isBlank() || !dictionary.equals(evidence.path("dictionaryVersion").asString(""))
                || metadata.isBlank() || (!fromCard && !metadata.equals(evidence.path("safetyMetadataVersion").asString("")))) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        for (String target : c.semanticIds()) {
            boolean verified = false;
            for (var value : slot.exposure().path("ingredientIds")) {
                if (target.equals(value.asString(""))) verified = true;
            }
            String name = null;
            for (var ingredient : slot.context().at("/card/ingredients")) {
                if (target.equals(ingredient.path("semanticId").asString(""))) name = ingredient.path("name").asString("");
            }
            if (name == null || name.isBlank() || !verified)
                throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
            repository.exclude(s, id, "INGREDIENT", target, name, release);
        }
    }

    private ObjectNode undo(Session s, SwipeCommand c, Action pending, Slot current, ProfileService.Safety safety) {
        if (pending == null || !pending.id().equals(c.pendingActionId())) throw new BusinessException(NOTHING_TO_UNDO);
        var data = pending.payload();
        if (!"GESTURE".equals(data.path("inputSource").asString(""))
                || !switch (data.path("gestureDirection").asString("")) {
                    case "LEFT" -> "TASTE_DISLIKE".equals(pending.type());
                    case "RIGHT" -> "LIKE".equals(pending.type());
                    case "UP" -> "SKIP".equals(pending.type());
                    default -> false;
                })
            throw new BusinessException(NOT_UNDOABLE);
        var restore = data.path("restoreContext");
        if (!pending.session().equals(s.id()) || restore.path("scopeGeneration").asLong(-1) != s.generation()
                || restore.path("nextSlotNo").asInt(-1) != current.no()) throw new BusinessException(RESTORE_NOT_ALLOWED);
        Slot previous = repository.slot(s, restore.path("sourceSlotNo").asInt(-1))
                .orElseThrow(() -> new BusinessException(RESTORE_NOT_ALLOWED));
        var ctx = previous.context();
        if (!s.scope().equals(restore.path("scopeKey").asString("")) || !s.mode().equals(restore.path("mode").asString(""))
                || !ctx.path("firstExposure").isObject() || !previous.exposed() || !"CONSUMED".equals(previous.state()) || !assigned(s, previous, "NONE")
                || !previous.product().equals(pending.product()) || !previous.snapshot().equals(restore.path("sourceSnapshotId").asString(""))
                || !ctx.path("countedExposureId").equals(restore.path("sourceExposureId"))
                || !safe(previous, safety)) throw new BusinessException(RESTORE_NOT_ALLOWED);
        if (!"READY".equals(ctx.path("gateEvidence").asString(""))) throw new BusinessException(CARD_NOT_READY);
        if (!(ctx.get("card") instanceof ObjectNode card)) throw new BusinessException(CARD_NOT_READY);
        repository.cancel(pending);
        repository.move(s, current, previous, true);
        ObjectNode restored = json.createObjectNode();
        for (String field : List.of("name", "brand", "imageUrls", "price", "discountPrice", "discountRate",
                "rating", "reviewCount", "soldOut", "requestedSlotType", "relaxationLevel", "ingredients", "reasonAvailable")) {
            if (card.has(field)) restored.set(field, card.get(field));
        }
        return restored.put("slotType", ctx.path("actualType").asString())
                .put("productId", previous.product()).put("wished", previous.wished())
                .put("cardToken", ctx.path("cardToken").asString()).put("presentationKind", "RESTORE");
    }
}
