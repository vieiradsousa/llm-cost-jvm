package llmcost.micrometer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import llmcost.PriceCalculator;
import llmcost.PriceResult;
import llmcost.Usage;
import org.junit.jupiter.api.Test;

class LlmCostMetricsTest {
    private static final PriceCalculator CALCULATOR = PriceCalculator.bundled();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void countsCostPerComponentAndOutcome() {
        LlmCostMetrics metrics = new LlmCostMetrics(registry);
        metrics.record(price("gpt-4o", 1_000_000, 0));
        metrics.record(price("gpt-4o", 1_000_000, 100_000));
        metrics.record(price("text-embedding-3-small", 0, 5));
        assertEquals(5.0, registry.get("llm.cost.usd")
                .tags("provider", "openai", "model", "gpt-4o", "component", "input_tokens").counter().count(), 1e-9);
        assertEquals(1.0, registry.get("llm.cost.usd").tags("component", "output_tokens").counter().count(), 1e-9);
        assertEquals(2.0, registry.get("llm.cost.calculations").tags("outcome", "complete").counter().count());
        assertEquals(1.0, registry.get("llm.cost.calculations").tags("outcome", "incomplete").counter().count());
    }

    @Test
    void hostileModelNamesDoNotCreateSeries() {
        LlmCostMetrics metrics = new LlmCostMetrics(registry);
        for (int i = 0; i < 1_000; i++) {
            metrics.record(price("random-" + i, 1, 1));
            metrics.record(price("ft:gpt-4o-2024-08-06:tenant-" + i, 1, 1));
        }
        assertEquals(1_000.0,
                registry.get("llm.cost.calculations").tags("outcome", "unknown_model").counter().count());
        assertEquals(2, registry.find("llm.cost.calculations").counters().size());
    }

    @Test
    void modelsAboveTheCapShareOneSeries() {
        LlmCostMetrics metrics = new LlmCostMetrics(registry, 1);
        for (String model : new String[] {"gpt-4o", "gpt-4o-mini", "o3", "gpt-4o"}) {
            metrics.record(price(model, 1, 0));
        }
        assertEquals(2.0, registry.get("llm.cost.calculations").tags("model", "gpt-4o").counter().count());
        assertEquals(2.0, registry.get("llm.cost.calculations").tags("model", "other").counter().count());
    }

    private static PriceResult price(String model, long input, long output) {
        return CALCULATOR.calculate("openai", model,
                Usage.builder().inputTokens(input).outputTokens(output).build(),
                Instant.parse("2026-12-01T00:00:00Z"));
    }
}
