package llmcost.micrometer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import llmcost.CostComponent;
import llmcost.Price;
import llmcost.PriceFailure;
import llmcost.PriceResult;

/**
 * Counts LLM cost in a Micrometer registry. Thread-safe.
 *
 * <ul>
 *   <li>{@code llm.cost.usd} with tags {@code provider}, {@code model} and {@code component}: estimated US dollars.
 *   <li>{@code llm.cost.calculations} with tags {@code provider}, {@code model} and {@code outcome}: how many
 *       results were {@code complete}, {@code incomplete} (see {@link Price#isComplete()}) or failed, by failure reason.
 * </ul>
 *
 * <p>Tag values come from the price catalog, never from caller input, and the number of distinct models is capped, so
 * a client that sends random model names cannot create time series. For the same reason there is no way to add a tag
 * per tenant or user here. Counters hold {@code double} values: use them for dashboards, not for invoices.
 */
public final class LlmCostMetrics {
    private static final int DEFAULT_MAX_MODELS = 100;

    private final MeterRegistry registry;
    private final int maxModels;
    private final Set<String> seenModels = new HashSet<>();

    /**
     * Creates metrics for at most 100 distinct provider and model pairs.
     *
     * @param registry the registry to count in
     */
    public LlmCostMetrics(MeterRegistry registry) {
        this(registry, DEFAULT_MAX_MODELS);
    }

    /**
     * Creates metrics with a custom cap.
     *
     * @param registry the registry to count in
     * @param maxModels how many distinct provider and model pairs get their own tag value; later ones are counted
     *     with the model {@code other}
     */
    public LlmCostMetrics(MeterRegistry registry, int maxModels) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.maxModels = maxModels;
    }

    /**
     * Counts one result.
     *
     * @param result the outcome of a calculation, including failures
     */
    public void record(PriceResult result) {
        if (result instanceof PriceFailure failure) {
            count("none", "none", failure.reason().name().toLowerCase(Locale.ROOT));
            return;
        }
        Price price = result.orElseThrow();
        String model = modelTag(price);
        count(price.providerId(), model, price.isComplete() ? "complete" : "incomplete");
        for (CostComponent component : price.components()) {
            Counter.builder("llm.cost.usd")
                    .description("Estimated cost of LLM API calls")
                    .baseUnit("usd")
                    .tags("provider", price.providerId(), "model", model, "component", component.usageKey())
                    .register(registry)
                    .increment(component.cost().doubleValue());
        }
    }

    private void count(String provider, String model, String outcome) {
        Counter.builder("llm.cost.calculations")
                .description("LLM price calculations by outcome")
                .tags("provider", provider, "model", model, "outcome", outcome)
                .register(registry)
                .increment();
    }

    private String modelTag(Price price) {
        String pair = price.providerId() + '\n' + price.modelId();
        synchronized (seenModels) {
            if (seenModels.contains(pair) || seenModels.size() < maxModels && seenModels.add(pair)) {
                return price.modelId();
            }
        }
        return "other";
    }
}
