package llmcost;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A model with its dated prices and request-specific variants. */
record Model(String id, MatchRule match, List<DatedPrices> prices, List<Variant> variants) {

    /** {@code constraint} is null when the prices always apply. */
    record DatedPrices(Constraint constraint, Map<String, Rate> rates) {
        boolean isActive(Instant at) {
            return constraint == null || constraint.isActive(at);
        }
    }

    record Variant(Map<String, String> when, DatedPrices prices) {
    }

    record Selected(Map<String, Rate> rates, boolean variantMatched) {
    }

    /** Later prices win; if none is active the first is used. Per price key, the first matching variant wins. */
    Selected select(Instant at, Map<String, String> context) {
        Map<String, Rate> standard = prices.get(0).rates();
        for (int i = prices.size() - 1; i >= 0; i--) {
            if (prices.get(i).isActive(at)) {
                standard = prices.get(i).rates();
                break;
            }
        }
        if (context.isEmpty()) {
            return new Selected(standard, false);
        }
        Map<String, Rate> overrides = new LinkedHashMap<>();
        boolean matched = false;
        for (Variant variant : variants) {
            if (variant.prices().isActive(at) && context.entrySet().containsAll(variant.when().entrySet())) {
                matched = true;
                variant.prices().rates().forEach(overrides::putIfAbsent);
            }
        }
        Map<String, Rate> resolved = new LinkedHashMap<>(standard);
        resolved.putAll(overrides);
        return new Selected(resolved, matched);
    }
}
