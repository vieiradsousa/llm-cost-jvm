package llmcost;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

/**
 * A billable unit. Containment of {@code dimensions} defines ancestry: {@code input_tokens} is an ancestor of
 * {@code cache_read_tokens}, so its count includes the cached tokens.
 */
record Unit(String usageKey, String priceKey, BigDecimal per, Map<String, String> dimensions) {

    boolean isAncestorOrSelfOf(Unit other) {
        return other.dimensions.entrySet().containsAll(dimensions.entrySet());
    }

    boolean isCompatibleWith(Unit other) {
        return dimensions.entrySet().stream()
                .allMatch(e -> other.dimensions.getOrDefault(e.getKey(), e.getValue()).equals(e.getValue()));
    }

    Map<String, String> joinDimensions(Unit other) {
        Map<String, String> joined = new HashMap<>(dimensions);
        joined.putAll(other.dimensions);
        return joined;
    }
}
