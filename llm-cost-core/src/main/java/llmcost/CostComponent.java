package llmcost;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * One line of a price breakdown.
 *
 * @param usageKey the unit billed, for example {@code cache_read_tokens}
 * @param quantity the quantity billed at this rate, excluding any part billed by a more specific component
 * @param rate the price in USD per {@code per} units
 * @param per how many units {@code rate} covers, for example 1000000
 * @param tierStart when a price tier applied, the input token count that had to be exceeded
 * @param cost the cost in USD
 */
public record CostComponent(
        String usageKey,
        BigDecimal quantity,
        BigDecimal rate,
        BigDecimal per,
        Optional<BigDecimal> tierStart,
        BigDecimal cost) {
}
