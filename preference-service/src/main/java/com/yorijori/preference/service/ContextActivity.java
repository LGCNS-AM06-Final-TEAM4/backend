package com.yorijori.preference.service;

import static com.yorijori.preference.service.CombinationContextService.*;

import com.yorijori.preference.dto.CombinationContext.*;
import com.yorijori.preference.repository.CombinationContextRepository.Signal;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** 각 요청에서 확정 원장으로 재구성한다. 체크포인트와 현재 판을 섞지 않는다. */
final class ContextActivity {
    private final Map<LocalDate, Day> days = new TreeMap<>();
    private final Map<Key, List<Observation>> prices = new TreeMap<>(
            Comparator.comparing(Key::department).thenComparing(Key::type));
    private final Set<LocalDate> priceDates = new TreeSet<>();
    private final List<Event> events = new ArrayList<>();
    private record Key(String department, String type) {}

    ContextActivity(List<Signal> signals, Set<String> dictionaries, JsonMapper json) {
        for (var s : signals) {
            id(s.product());
            dictionaries.add(id(s.dictionary()));
            switch (s.type()) {
                case "PRICE_DISLIKE" -> {
                    require(s.price() != null, Failure.PRICE);
                    var key = new Key(id(s.department()), id(s.productType()));
                    priceDates.add(s.date());
                    prices.computeIfAbsent(key, k -> new ArrayList<>())
                            .add(new Observation(s.date(), s.product(), number(s.price().longValueExact())));
                }
                case "GENERAL_MODAL" -> {
                    require(UUID.fromString(s.id()).toString().equalsIgnoreCase(s.id()));
                    events.add(new Event(s.id(), s.date(), s.product(), ids(json, s.attributes()),
                            id(s.catalog()), s.dictionary()));
                }
                default -> days.computeIfAbsent(s.date(), d -> new Day()).apply(s, ids(json, s.attributes()));
            }
        }
    }

    Price price() {
        var groups = prices.entrySet().stream()
                .map(e -> new Group(e.getKey().department(), e.getKey().type(), e.getValue())).toList();
        return new Price(groups.isEmpty() ? "EMPTY" : "HAS_OBSERVATIONS", "dislike_cdf_nondecreasing",
                List.copyOf(priceDates), groups);
    }

    Modal modal() {
        return new Modal(events.isEmpty() ? "EMPTY" : "HAS_EVENTS", "general-modal-jaccard-max-v1", "0.3",
                events.stream().map(Event::activityDate).distinct().toList(), events);
    }

    private static final class Amount {
        double positive;
        double negative;
    }

    private static final class Day {
        long likes;
        long dislikes;
        final Map<String, Double> likeSignals = new HashMap<>();
        final Map<String, Amount> stats = new TreeMap<>();

        // SQL은 확정 순번대로 LIKE를 먼저 읽고, 찜은 상품 ID 순서로 초과분만 더한다.
        void apply(Signal s, List<String> attrs) {
            require(s.weight() != null);
            double signal = s.weight().doubleValue();
            switch (s.type()) {
                case "LIKE" -> {
                    require(signal == 1);
                    likes++;
                    likeSignals.merge(s.product(), signal, Double::sum);
                }
                case "TASTE_DISLIKE" -> {
                    require(signal == -1);
                    dislikes++;
                }
                case "WISH" -> {
                    require(signal == 1.5);
                    signal = Math.max(0, signal - likeSignals.getOrDefault(s.product(), 0.0));
                }
                default -> throw new IllegalStateException();
            }
            if (signal == 0 || attrs.isEmpty()) return;
            double delta = signal / attrs.size();
            for (var attr : attrs) {
                var amount = stats.computeIfAbsent(attr, k -> new Amount());
                if (delta > 0) amount.positive += delta;
                else amount.negative -= delta;
            }
        }
    }

    General general() {
        var sums = new TreeMap<String, Double>();
        var buckets = new ArrayList<Bucket>();
        days.forEach((date, day) -> {
            var stats = new ArrayList<Stat>();
            day.stats.forEach((attr, amount) -> {
                double p = amount.positive;
                double n = amount.negative;
                sums.merge(attr, (p - n) / (p + n + 1), Double::sum);
                stats.add(new Stat(attr, decimal(p), decimal(n)));
            });
            buckets.add(new Bucket(date, number(day.likes), number(day.dislikes), stats));
        });
        var weights = sums.entrySet().stream()
                .map(e -> new Weight(e.getKey(), decimal(e.getValue() / days.size()))).toList();
        return new General(days.isEmpty() ? "EMPTY" : "HAS_ACTIVITY", 2, "binary64-num03-v1",
                "activity_day_count", "1", List.copyOf(days.keySet()), buckets, weights);
    }

    private static String decimal(double value) {
        require(Double.isFinite(value));
        return BigDecimal.valueOf(value).stripTrailingZeros().toString();
    }
}
