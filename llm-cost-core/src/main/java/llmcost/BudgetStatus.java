package llmcost;

import java.math.BigDecimal;

/**
 * A consistent view of one budget key.
 *
 * @param limit the limit
 * @param spent the sum of settled costs
 * @param reserved the sum of open reservations
 */
public record BudgetStatus(BigDecimal limit, BigDecimal spent, BigDecimal reserved) {

    /**
     * What can still be reserved.
     *
     * @return the limit minus spent and reserved; negative if actual costs exceeded their reservations
     */
    public BigDecimal remaining() {
        return limit.subtract(spent).subtract(reserved);
    }
}
