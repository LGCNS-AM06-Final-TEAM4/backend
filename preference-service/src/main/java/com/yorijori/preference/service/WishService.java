package com.yorijori.preference.service;

import static com.yorijori.preference.dto.WishCommand.Operation.*;
import static com.yorijori.preference.exception.SwipeErrorCode.*;
import static com.yorijori.preference.exception.WishErrorCode.*;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.domain.WishProduct;
import com.yorijori.preference.dto.WishCommand;
import com.yorijori.preference.dto.WishCommand.Target;
import com.yorijori.preference.repository.*;
import com.yorijori.preference.repository.HomeRepository.State;
import com.yorijori.preference.repository.WishRepository.Row;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@RequiredArgsConstructor
public class WishService {
    private final RecommendationQueue recommendations;
    private final OnboardingService transactions;
    private final OnboardingRepository users;
    private final HomeRepository home;
    private final SwipeRepository commands;
    private final WishRepository wishes;
    private final ContributionRepository contributions;
    private final ActivityService activity;
    private final WishProducts products;
    private final JsonMapper json;

    private State lock(String user) {
        users.lockUser(user);
        if (users.withdrawn(user)) throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        return home.state(user);
    }

    public JsonNode change(String user, WishCommand c) {
        String hash = OnboardingService.requestHash(List.of(c.operation(),c.epoch(),c.targets()));
        // 새 ADD만 상품을 조회한다. 외부 호출 중에는 DB 잠금을 해제하고, 돌아오면 세대와 명령을 재검증한다.
        var result = transactions.write(() -> apply(user,c,hash,null));
        if (result != null) return result;
        String id = c.targets().get(0).productId();
        var found = products.lookup(List.of(id));
        return transactions.write(() -> apply(user,c,hash,found));
    }

    private JsonNode apply(String user, WishCommand c, String hash, Map<String,WishProduct> found) {
        if (!commands.claim(user,c.key())) throw new BusinessException(CommonErrorCode.COMMAND_IN_PROGRESS);
        State u = lock(user);
        if (u.epoch() != c.epoch()) throw new BusinessException(STALE_EPOCH);
        var saved = commands.receipt(user,c.key());
        if (saved.isPresent()) {
            var receipt = saved.get();
            if (receipt.epoch() != u.epoch()) throw new BusinessException(STALE_EPOCH);
            if (!hash.equals(receipt.hash())) throw new BusinessException(CommonErrorCode.COMMAND_PAYLOAD_MISMATCH);
            return receipt.response().body();
        }

        var current = active(user,c.targets().stream().map(Target::productId).toList());
        String id = c.targets().get(0).productId();
        ObjectNode body = base(u);
        boolean changed;
        if (c.operation() == WISH_ADD) {
            Target target = current.get(id);
            changed = target == null;
            if (changed) {
                if (found == null) return null;
                WishProduct product = found.get(id);
                if (product == null) throw new BusinessException(PRODUCT_NOT_FOUND);
                if (product.dictionaryVersion() == null || product.dictionaryVersion().isBlank()) {
                    throw new BusinessException(PRODUCT_LOOKUP_UNAVAILABLE);
                }
                target = wishes.add(u,c,product);
            }
            state(body,id,target);
        } else {
            var removals = new ArrayList<Target>();
            for (Target t : c.targets()) {
                Target active = current.get(t.productId());
                if (t.equals(active)) removals.add(t);
                else if (active != null || !wishes.removed(user,t)) throw new BusinessException(WISH_CONFLICT);
            }
            for (Target t : removals) {
                if (!wishes.remove(u,c,t)) throw new BusinessException(WISH_CONFLICT);
            }
            changed = !removals.isEmpty();
            if (c.operation() == WISH_BATCH_REMOVE) body.put("removedCount",removals.size());
            else body.put("productId",id).put("wished",false);
        }
        if (changed) {
            contributions.wishes(user,c.key(),u.epoch());
            wishes.journal(u,c);
            activity.refresh(user);
            recommendations.changed(user,false);
        }
        body.put("authorityRevision",Long.toString(u.revision()+(changed ? 1 : 0)));
        body.put("wishCount",wishes.count(user));
        home.receipt(u,c.key(),hash,c.operation().name(),body);
        return body;
    }

    private Map<String,Target> active(String user, List<String> ids) {
        return wishes.rows(user,ids).stream().map(Row::target)
                .collect(Collectors.toMap(Target::productId,Function.identity()));
    }

    private ObjectNode base(State u) {
        return json.createObjectNode().put("epoch",Long.toString(u.epoch()));
    }

    private void state(ObjectNode item, String id, Target target) {
        item.put("productId",id).put("wished",target != null);
        if (target == null) {
            item.putNull("activeAddEventId").putNull("wishlistRevision").putNull("wishTag");
        } else {
            item.put("activeAddEventId",target.activeAddEventId()).put("wishlistRevision",target.wishlistRevision())
                    .put("wishTag",target.tag());
        }
    }

    public JsonNode status(String user, List<String> ids) {
        return transactions.write(() -> {
            var body = base(lock(user));
            var current = active(user,ids);
            var items = body.putArray("items");
            for (String id : ids) state(items.addObject(),id,current.get(id));
            return body;
        });
    }

    private record Snapshot(State state, List<Row> rows) {}
    private record Cursor(String scope, Instant addedAt, long revision, String productId) {}

    private String scope(State u, String category) {
        return OnboardingService.requestHash(List.of("WISH_LIST",u.user(),u.epoch(),category == null ? "ALL" : category));
    }

    private boolean beforeOrAtCursor(Row row, Cursor cursor) {
        int byTime = row.addedAt().compareTo(cursor.addedAt());
        if (byTime != 0) return byTime > 0;
        long revision = Long.parseLong(row.target().wishlistRevision());
        if (revision != cursor.revision()) return revision > cursor.revision();
        return Arrays.compareUnsigned(row.target().productId().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                cursor.productId().getBytes(java.nio.charset.StandardCharsets.UTF_8)) <= 0;
    }

    public JsonNode list(String user, String category, String cursor, int limit) {
        var snapshot = transactions.write(() -> new Snapshot(lock(user),wishes.rows(user,null)));
        var u = snapshot.state();
        Cursor after = cursor == null ? null : decode(cursor,u,category);
        var rows = snapshot.rows();
        var display = products.lookup(rows.stream().map(r -> r.target().productId()).toList());
        var counts = new TreeMap<String,Integer>();
        var body = base(u).put("allCount",rows.size());
        var items = body.putArray("items");
        int total = 0;
        boolean more = false;
        Row last = null;
        for (Row row : rows) {
            var target = row.target();
            String id = target.productId();
            var p = display.get(id);
            String group = p == null ? null : p.categoryId();
            if (group != null) counts.merge(group,1,Integer::sum);
            if (category != null && !category.equals(group)) continue;
            total++;
            if (after != null && beforeOrAtCursor(row,after)) continue;
            if (items.size() == limit) {
                more = true;
                continue;
            }
            last = row;
            var item = items.addObject();
            state(item,id,target);
            item.put("wishedAt",row.addedAt().toString());
            item.put("name",p == null ? "상품 정보를 확인할 수 없어요" : p.name());
            item.put("imageUrl",p == null ? null : p.imageUrl());
            item.put("price",p == null ? null : p.price());
            item.put("discountPrice",p == null ? null : p.discountPrice());
            item.put("discountRate",p == null ? null : p.discountRate());
            item.put("soldOut",p == null ? null : p.soldOut());
        }
        var groups = body.putArray("categoryCounts");
        counts.forEach((id,n) -> groups.addObject().put("categoryId",id).put("count",n));
        body.put("totalCount",total).put("hasNext",more).putNull("nextCursor");
        if (more) {
            var next = new Cursor(scope(u,category),last.addedAt(),Long.parseLong(last.target().wishlistRevision()),
                    last.target().productId());
            body.put("nextCursor",Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(next)));
        }
        return body;
    }

    private Cursor decode(String token, State u, String category) {
        try {
            if (token.length() > 2048) throw new BusinessException(CURSOR_INVALID);
            var c = json.readValue(Base64.getUrlDecoder().decode(token),Cursor.class);
            if (c == null || !scope(u,category).equals(c.scope()) || c.revision()<0
                    || c.addedAt()==null || !WishCommand.validId(c.productId())) throw new BusinessException(CURSOR_INVALID);
            return c;
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException e) {
            throw new BusinessException(CURSOR_INVALID);
        }
    }
}
