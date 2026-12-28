package llmcost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Hand-checked examples; {@link GoldenTest} covers the breadth. */
class PriceCalculatorTest {
    private static final Instant AT = Instant.parse("2026-12-01T00:00:00Z");
    private static final PriceCalculator CALCULATOR = PriceCalculator.bundled();

    @Test
    void breaksDownCachedInput() {
        // claude-sonnet-4-5: $3 input, $0.30 cache read, $3.75 cache write, $15 output per million tokens.
        Price price = CALCULATOR.calculate("anthropic", "claude-sonnet-4-5", Usage.builder()
                .inputTokens(10_000).cacheReadTokens(6_000).cacheWriteTokens(1_000).outputTokens(500).build(), AT)
                .orElseThrow();
        assertMoney("0.02205", price.totalCost()); // 3000*3 + 6000*0.3 + 1000*3.75 + 500*15, per million
        assertMoney("0.01455", price.inputCost());
        assertMoney("0.0075", price.outputCost());
        assertEquals(new BigDecimal(3_000), component(price, "input_tokens").quantity());
        assertEquals(4, price.components().size());
        assertTrue(price.isComplete());
        assertEquals(PriceCatalog.bundled().version(), price.snapshotVersion());
    }

    /** Field names and values as in Anthropic's usage object, where input_tokens leaves out cached tokens. */
    @Test
    void addsUpSeparatelyReportedCacheTokens() {
        Price price = CALCULATOR.calculate("anthropic", "claude-sonnet-4-5", Usage.builder()
                .inputTokensExcludingCache(10_000, 6_000, 0).outputTokens(500).build(), AT).orElseThrow();
        assertMoney("0.0393", price.totalCost()); // 10000*3 + 6000*0.3 + 500*15, per million
        assertTrue(price.isComplete());

        Usage mixedLifetimes = Usage.builder().inputTokensExcludingCache(1_000, 0, 248).cacheWrite1hTokens(100).build();
        assertEquals(new BigDecimal(1_248), mixedLifetimes.quantities().get("input_tokens"));
        // 1000*3 + 148 five-minute writes*3.75 + 100 one-hour writes*6, per million
        assertMoney("0.004155",
                CALCULATOR.calculate("anthropic", "claude-sonnet-4-5", mixedLifetimes, AT).orElseThrow().totalCost());
    }

    @Test
    void separatelyReportedTokensCannotHideNegativesOrOverflow() {
        Usage.Builder usage = Usage.builder();
        assertThrows(IllegalArgumentException.class, () -> usage.inputTokensExcludingCache(-5, 10, 0));
        assertThrows(IllegalArgumentException.class, () -> usage.inputTokensExcludingCache(10, -5, 0));
        assertThrows(IllegalArgumentException.class, () -> usage.inputTokensExcludingCache(10, 0, -5));
        assertThrows(IllegalArgumentException.class, () -> usage.inputTokensExcludingCache(Long.MAX_VALUE, 1, 1));
    }

    @Test
    void tierAppliesToTheWholeRequestAndOnlyAboveItsStart() {
        Price at = CALCULATOR.calculate("anthropic", "claude-sonnet-4-5",
                Usage.builder().inputTokens(200_000).build(), AT).orElseThrow();
        Price above = CALCULATOR.calculate("anthropic", "claude-sonnet-4-5",
                Usage.builder().inputTokens(200_001).build(), AT).orElseThrow();
        assertMoney("0.6", at.totalCost());
        assertMoney("1.200006", above.totalCost());
        assertEquals(Optional.empty(), at.components().get(0).tierStart());
        assertEquals(Optional.of(new BigDecimal(200_000)), above.components().get(0).tierStart());
    }

    @Test
    void unknownReferencesAreFailuresNotZero() {
        Usage usage = Usage.builder().inputTokens(1).build();
        PriceResult model = CALCULATOR.calculate("openai", "no-such-model", usage, AT);
        assertEquals(PriceFailure.Reason.UNKNOWN_MODEL, ((PriceFailure) model).reason());
        assertThrows(IllegalStateException.class, model::orElseThrow);
        PriceResult provider = CALCULATOR.calculate("no-such-provider", "gpt-4o", usage, AT);
        assertEquals(PriceFailure.Reason.UNKNOWN_PROVIDER, ((PriceFailure) provider).reason());
    }

    @Test
    void contradictoryUsageIsAFailure() {
        PriceResult result = CALCULATOR.calculate("openai", "gpt-4o",
                Usage.builder().inputTokens(10).cacheReadTokens(11).build(), AT);
        assertEquals(PriceFailure.Reason.INVALID_USAGE, ((PriceFailure) result).reason());
    }

    @Test
    void flagsUsageWithoutARate() {
        Price price = CALCULATOR.calculate("openai", "text-embedding-3-small", Usage.builder()
                .inputTokens(1_000).outputTokens(7).quantity("hologram_tokens", 3).webSearches(0).build(), AT)
                .orElseThrow();
        assertFalse(price.isComplete());
        assertEquals(Map.of("output_tokens", new BigDecimal(7), "hologram_tokens", new BigDecimal(3)), price.unpriced());
    }

    @Test
    void aModelWithoutAnyRatesIsNotSilentlyFree() {
        Price price = CALCULATOR.calculate("openai", "omni-moderation-latest",
                Usage.builder().inputTokens(1_000).build(), AT).orElseThrow();
        assertMoney("0", price.totalCost());
        assertEquals(Map.of("input_tokens", new BigDecimal(1_000)), price.unpriced());
    }

    @Test
    void reportsWhenABroaderRateCoveredAComponent() {
        Price covered = CALCULATOR.calculate("openai", "o3", Usage.builder()
                .outputTokens(100).outputReasoningTokens(80).build(), AT).orElseThrow();
        assertEquals(Map.of("output_reasoning_tokens", "output_tokens"), covered.foldedInto());
        assertTrue(covered.isComplete());

        Price excess = CALCULATOR.calculate("openai", "o3", Usage.builder()
                .outputTokens(100).outputReasoningTokens(130).build(), AT).orElseThrow();
        assertEquals(Map.of("output_reasoning_tokens", new BigDecimal(30)), excess.unpriced());
    }

    @Test
    void contextSelectsAVariantAndSaysSo() {
        Usage usage = Usage.builder().inputTokens(1_000_000).outputTokens(1_000_000).build();
        PriceRequest.Builder request = PriceRequest.builder("o3", usage).provider("openai").at(AT);
        assertFalse(CALCULATOR.calculate(request.build()).orElseThrow().variantMatched());
        Price batch = CALCULATOR.calculate(request.context("processing", "batch").build()).orElseThrow();
        assertMoney("5", batch.totalCost()); // the example in the upstream README
        assertTrue(batch.variantMatched());
    }

    @Test
    void anIgnoredContextIsNotComplete() {
        Usage usage = Usage.builder().inputTokens(1_000_000).build();
        Price price = CALCULATOR.calculate(PriceRequest.builder("o3", usage)
                .provider("azure").at(AT).context("processing", "batch").build()).orElseThrow();
        assertMoney("2", price.totalCost()); // the standard price, as upstream
        assertTrue(price.contextIgnored());
        assertFalse(price.isComplete());
    }

    @Test
    void anEmptyUsageIsNotComplete() {
        assertFalse(CALCULATOR.calculate("openai", "gpt-4o", Usage.builder().build(), AT).orElseThrow().isComplete());
        assertTrue(CALCULATOR.calculate("openai", "gpt-4o", Usage.builder().inputTokens(0).build(), AT)
                .orElseThrow().isComplete());
    }

    @Test
    void namesTheFallbackPriceList() {
        Price price = CALCULATOR.calculate("azure", "o3", Usage.builder().inputTokens(1).build(), AT).orElseThrow();
        assertEquals("azure", price.providerId());
        assertTrue(List.of("azure", "openai").contains(price.rateProviderId()));
        Price claude = CALCULATOR.calculate("azure", "claude-3-haiku-20240307",
                Usage.builder().inputTokens(1).build(), AT).orElseThrow();
        assertEquals("anthropic", claude.rateProviderId());
    }

    @Test
    void rejectsImpossibleQuantities() {
        Usage.Builder usage = Usage.builder();
        assertThrows(IllegalArgumentException.class, () -> usage.inputTokens(-1));
        assertThrows(IllegalArgumentException.class, () -> usage.quantity("requests", 2));
        assertThrows(IllegalArgumentException.class, () -> usage.quantity("input_tokens", new BigDecimal("1E+999999999")));
        assertThrows(IllegalArgumentException.class, () -> usage.quantity("input_tokens", new BigDecimal("1E-999999999")));
    }

    private static CostComponent component(Price price, String usageKey) {
        return price.components().stream().filter(c -> c.usageKey().equals(usageKey)).findFirst().orElseThrow();
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), () -> expected + " but was " + actual);
    }
}
