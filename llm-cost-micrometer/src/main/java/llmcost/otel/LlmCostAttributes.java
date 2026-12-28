package llmcost.otel;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import java.util.List;
import java.util.Locale;
import llmcost.Price;
import llmcost.PriceFailure;
import llmcost.PriceResult;

/**
 * Records a price on an OpenTelemetry span.
 *
 * <p>The OpenTelemetry GenAI semantic conventions define token usage attributes but no cost attribute, so these use
 * the library's own {@code llmcost.} prefix and are not a standard. Attributes in the {@code gen_ai.} namespace are
 * left to your GenAI instrumentation and never written here.
 */
public final class LlmCostAttributes {
    /** Estimated total in US dollars. Absent if there is no price. */
    public static final AttributeKey<Double> TOTAL_USD = AttributeKey.doubleKey("llmcost.total_usd");
    /** Estimated cost of input in US dollars. Absent if there is no price. */
    public static final AttributeKey<Double> INPUT_USD = AttributeKey.doubleKey("llmcost.input_usd");
    /** Estimated cost of output in US dollars. Absent if there is no price. */
    public static final AttributeKey<Double> OUTPUT_USD = AttributeKey.doubleKey("llmcost.output_usd");
    /** {@code complete}, {@code incomplete}, or the failure reason in lower case. */
    public static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("llmcost.outcome");
    /** Usage keys that no rate covered. Absent if there are none. */
    public static final AttributeKey<List<String>> UNPRICED = AttributeKey.stringArrayKey("llmcost.unpriced");
    /** The price data that was used. Absent if there is no price. */
    public static final AttributeKey<String> SNAPSHOT_VERSION = AttributeKey.stringKey("llmcost.snapshot_version");

    private LlmCostAttributes() {
    }

    /**
     * Sets the attributes on a span.
     *
     * @param span the span of the LLM call
     * @param result the outcome of the calculation, including failures
     */
    public static void record(Span span, PriceResult result) {
        if (result instanceof PriceFailure failure) {
            span.setAttribute(OUTCOME, failure.reason().name().toLowerCase(Locale.ROOT));
            return;
        }
        Price price = result.orElseThrow();
        span.setAttribute(TOTAL_USD, price.totalCost().doubleValue());
        span.setAttribute(INPUT_USD, price.inputCost().doubleValue());
        span.setAttribute(OUTPUT_USD, price.outputCost().doubleValue());
        span.setAttribute(OUTCOME, price.isComplete() ? "complete" : "incomplete");
        span.setAttribute(SNAPSHOT_VERSION, price.snapshotVersion());
        if (!price.unpriced().isEmpty()) {
            span.setAttribute(UNPRICED, List.copyOf(price.unpriced().keySet()));
        }
    }
}
