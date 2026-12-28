package llmcost;

import java.math.BigDecimal;
import java.util.List;

/**
 * A price per {@code Unit.per}, optionally tiered. Tiers are thresholds, not brackets: once total input tokens
 * exceed a tier's start, that tier's price applies to every unit in the request.
 */
record Rate(BigDecimal base, List<Tier> tiers) {

    record Tier(BigDecimal start, BigDecimal price) {
    }

    /** The highest tier whose start is strictly below {@code totalInputTokens}, or null for the base price. */
    Tier tierFor(BigDecimal totalInputTokens) {
        for (int i = tiers.size() - 1; i >= 0; i--) {
            if (totalInputTokens.compareTo(tiers.get(i).start()) > 0) {
                return tiers.get(i);
            }
        }
        return null;
    }
}
