package llmcost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Compares every row produced by golden/generate_golden.py from the upstream Python package. */
class GoldenTest {

    @Test
    void lookupsMatchPython() throws IOException {
        PriceCalculator calculator = PriceCalculator.bundled();
        Usage none = Usage.builder().build();
        List<String> differences = new ArrayList<>();
        List<List<?>> rows = rows("golden-lookups.jsonl");
        for (List<?> row : rows) {
            PriceResult result = calculator.calculate(PriceRequest.builder((String) row.get(2), none)
                    .provider((String) row.get(0))
                    .providerApiUrl((String) row.get(1))
                    .build());
            Object actual = result instanceof Price price
                    ? List.of(price.providerId(), price.modelId())
                    : ((PriceFailure) result).reason().name();
            if (!actual.equals(row.get(3))) {
                differences.add(row + " but was " + actual);
            }
        }
        assertTrue(rows.size() > 10_000, "golden file is truncated");
        assertEquals(List.of(), differences);
    }

    @Test
    void bundledPricesMatchPython() throws IOException {
        comparePrices(PriceCatalog.bundled(), "golden-prices.jsonl", 9_000);
    }

    @Test
    void syntheticPricesMatchPython() throws IOException {
        try (InputStream in = resource("synthetic-prices.json")) {
            comparePrices(PriceCatalog.load(in), "golden-synthetic.jsonl", 1_000);
        }
    }

    private static void comparePrices(PriceCatalog catalog, String file, int minimumRows) throws IOException {
        PriceCalculator calculator = new PriceCalculator(catalog);
        List<String> differences = new ArrayList<>();
        List<List<?>> rows = rows(file);
        for (List<?> row : rows) {
            Usage.Builder usage = Usage.builder();
            ((Map<?, ?>) row.get(4)).forEach((k, v) -> usage.quantity((String) k, new BigDecimal((String) v)));
            PriceRequest.Builder request = PriceRequest.builder((String) row.get(1), usage.build())
                    .provider((String) row.get(0))
                    .at(Instant.parse((String) row.get(2)));
            ((Map<?, ?>) row.get(3)).forEach((k, v) -> request.context((String) k, (String) v));
            PriceResult result = calculator.calculate(request.build());
            if (!matches(row.get(5), result)) {
                differences.add(row + " but was " + result);
            }
            if (result instanceof Price price) {
                assertBreakdownAddsUp(price);
            }
        }
        assertTrue(rows.size() > minimumRows, "golden file is truncated");
        assertEquals(List.of(), differences);
    }

    private static boolean matches(Object expected, PriceResult result) {
        if (result instanceof PriceFailure failure) {
            return failure.reason().name().equals(expected);
        }
        Price price = (Price) result;
        return expected instanceof List<?> list
                && price.providerId().equals(list.get(0))
                && price.modelId().equals(list.get(1))
                && price.inputCost().compareTo(new BigDecimal((String) list.get(2))) == 0
                && price.outputCost().compareTo(new BigDecimal((String) list.get(3))) == 0
                && price.totalCost().compareTo(new BigDecimal((String) list.get(4))) == 0;
    }

    private static void assertBreakdownAddsUp(Price price) {
        BigDecimal sum = price.components().stream().map(CostComponent::cost).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertTrue(sum.subtract(price.totalCost()).abs().compareTo(new BigDecimal("1E-20")) < 0, price::toString);
    }

    private static List<List<?>> rows(String file) throws IOException {
        List<List<?>> rows = new ArrayList<>();
        try (InputStream in = resource(file)) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                rows.add((List<?>) JsonReader.parse(line));
            }
        }
        return rows;
    }

    private static InputStream resource(String name) {
        return GoldenTest.class.getResourceAsStream(name);
    }
}
