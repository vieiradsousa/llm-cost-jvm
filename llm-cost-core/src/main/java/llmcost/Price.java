package llmcost;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An estimated price in USD. Check {@link #isComplete()} before treating {@link #totalCost()} as the whole cost.
 *
 * @param totalCost the total; includes components that are neither input nor output, such as web searches
 * @param inputCost the cost of input components
 * @param outputCost the cost of output components
 * @param components the breakdown; components with a zero quantity are left out
 * @param unpriced reported quantities that no rate covers, by usage key; they are not in the total
 * @param foldedInto reported usage keys without a rate of their own, mapped to the broader key whose rate covered
 *     them, for example {@code output_reasoning_tokens} to {@code output_tokens}. If several of them share a broader
 *     key and together exceed its quantity, the usage contradicts itself but is not flagged: compare them yourself
 * @param unsupportedRates price keys of the model whose unit is unknown, so they could not be applied
 * @param providerId the matched provider
 * @param modelId the matched model
 * @param rateProviderId the provider whose price list was used; differs from {@code providerId} when that provider
 *     has no price of its own and falls back to another, as Azure does to OpenAI
 * @param variantMatched whether the request context selected a price variant; if false, the standard price was used
 * @param contextIgnored whether a request context was given but no price variant matches it, so this is the standard
 *     price although another rate, such as batch, was asked for
 * @param usageEmpty whether the usage reported nothing at all, not even a zero
 * @param snapshotVersion the {@link PriceCatalog#version()} that supplied the rates
 */
public record Price(
        BigDecimal totalCost,
        BigDecimal inputCost,
        BigDecimal outputCost,
        List<CostComponent> components,
        Map<String, BigDecimal> unpriced,
        Map<String, String> foldedInto,
        Set<String> unsupportedRates,
        String providerId,
        String modelId,
        String rateProviderId,
        boolean variantMatched,
        boolean contextIgnored,
        boolean usageEmpty,
        String snapshotVersion) implements PriceResult {

    /**
     * Whether the total can be taken as the estimate for what was asked. It is not complete if a reported quantity has
     * no rate (which includes every use of a model without known rates), a rate could not be applied, the request
     * context was ignored, or the usage was empty.
     *
     * @return true if nothing is known to be wrong with the total
     */
    public boolean isComplete() {
        return unpriced.isEmpty() && unsupportedRates.isEmpty() && !contextIgnored && !usageEmpty;
    }

    @Override
    public Price orElseThrow() {
        return this;
    }
}
