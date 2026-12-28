package llmcost.otel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.time.Instant;
import java.util.List;
import llmcost.PriceCalculator;
import llmcost.PriceCatalog;
import llmcost.Usage;
import org.junit.jupiter.api.Test;

class LlmCostAttributesTest {

    @Test
    void recordsAPrice() {
        assertEquals(Attributes.builder()
                .put(LlmCostAttributes.TOTAL_USD, 3.5)
                .put(LlmCostAttributes.INPUT_USD, 2.5)
                .put(LlmCostAttributes.OUTPUT_USD, 1.0)
                .put(LlmCostAttributes.OUTCOME, "complete")
                .put(LlmCostAttributes.SNAPSHOT_VERSION, PriceCatalog.bundled().version())
                .build(), record("gpt-4o", 1_000_000, 100_000));
    }

    @Test
    void recordsUnpricedUsage() {
        Attributes attributes = record("text-embedding-3-small", 0, 5);
        assertEquals("incomplete", attributes.get(LlmCostAttributes.OUTCOME));
        assertEquals(List.of("output_tokens"), attributes.get(LlmCostAttributes.UNPRICED));
    }

    @Test
    void aFailureHasNoCost() {
        assertEquals(Attributes.of(LlmCostAttributes.OUTCOME, "unknown_model"), record("no-such-model", 1, 1));
    }

    private static Attributes record(String model, long input, long output) {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        try (SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            Span span = provider.get("test").spanBuilder("chat").startSpan();
            LlmCostAttributes.record(span, PriceCalculator.bundled().calculate("openai", model,
                    Usage.builder().inputTokens(input).outputTokens(output).build(),
                    Instant.parse("2026-12-01T00:00:00Z")));
            span.end();
            return exporter.getFinishedSpanItems().get(0).getAttributes().toBuilder().build();
        }
    }
}
