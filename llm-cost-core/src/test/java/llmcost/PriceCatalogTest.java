package llmcost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PriceCatalogTest {
    private static final String V2_ARRAY = """
            [{"id": "acme", "name": "Acme", "api_pattern": "https://acme\\\\.example", "future_field": 1, "models": [
              {"id": "m", "match": {"equals": "m"}, "prices": {"input_mtok": 2, "output_mtok": null}}]}]
            """;

    @Test
    void bundledDataIsTheRecordedSnapshot() throws IOException {
        Properties snapshot = new Properties();
        try (InputStream properties = PriceCatalog.class.getResourceAsStream("snapshot.properties");
                InputStream prices = PriceCatalog.class.getResourceAsStream("prices.json")) {
            snapshot.load(properties);
            assertEquals(snapshot.getProperty("sha256"), PriceCatalog.sha256(prices.readAllBytes()));
        }
        assertEquals("genai-prices@" + snapshot.getProperty("commit"), PriceCatalog.bundled().version());
        assertTrue(snapshot.getProperty("commit").matches("[0-9a-f]{40}"));
    }

    @Test
    void loadsAProviderArrayFromAPathWithBundledUnits(@TempDir Path dir) throws IOException {
        Path file = Files.writeString(dir.resolve("prices.json"), V2_ARRAY);
        PriceCatalog catalog = PriceCatalog.load(file);
        Price price = new PriceCalculator(catalog)
                .calculate("acme", "m", Usage.builder().inputTokens(1_000_000).outputTokens(5).build(), Instant.EPOCH)
                .orElseThrow();
        assertEquals(0, new BigDecimal(2).compareTo(price.totalCost()));
        assertEquals(new BigDecimal(5), price.unpriced().get("output_tokens"));
        assertEquals("sha256:" + PriceCatalog.sha256(Files.readAllBytes(file)), price.snapshotVersion());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "null", "{}", "{\"providers\": []}", "{\"units\": {}}", "[1]", "[{}]",
        "{\"units\": {\"a\": {\"per\": 0, \"dimensions\": {}}}, \"providers\": []}",
        "{\"units\": {\"a\": {\"dimensions\": {}}}, \"providers\": []}",
        "{\"units\": {\"a\": {\"per\": 1, \"dimensions\": {}}, \"b\": {\"per\": 1, \"dimensions\": {}}}, \"providers\": []}"
    })
    void rejectsUnexpectedStructure(String json) {
        assertRejected(json);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "'match': {'glob': 'm'}, 'prices': {}",
        "'match': {}, 'prices': {}",
        "'match': {'equals': 'm', 'contains': 'm'}, 'prices': {}",
        "'match': {'regex': '('}, 'prices': {}",
        "'match': {'equals': 'm'}",
        "'match': {'equals': 'm'}, 'prices': []",
        "'match': {'equals': 'm'}, 'prices': {'input_mtok': -1}",
        "'match': {'equals': 'm'}, 'prices': {'input_mtok': '1'}",
        "'match': {'equals': 'm'}, 'prices': {'input_mtok': {'base': 1}}",
        "'match': {'equals': 'm'}, 'prices': [{'constraint': {'weekday': 'Mon'}, 'prices': {}}]",
        "'match': {'equals': 'm'}, 'prices': [{'constraint': {'start_date': '2026-02-30'}, 'prices': {}}]",
        "'match': {'equals': 'm'}, 'prices': {}, 'price_variants': [{'when': {}, 'prices': {}}]"
    })
    void rejectsModelsItCannotPriceFaithfully(String fields) {
        String model = ("{'id': 'm', " + fields + "}").replace('\'', '"');
        assertRejected("[{\"id\": \"p\", \"api_pattern\": \"x\", \"models\": [" + model + "]}]");
    }

    @Test
    void rejectsTruncatedRealData() throws IOException {
        byte[] json;
        try (InputStream in = PriceCatalog.class.getResourceAsStream("prices.json")) {
            json = in.readAllBytes();
        }
        for (int length = 1; length < json.length; length += json.length / 50) {
            byte[] truncated = Arrays.copyOf(json, length);
            assertThrows(PriceDataException.class, () -> PriceCatalog.load(new ByteArrayInputStream(truncated)));
        }
    }

    private static void assertRejected(String json) {
        InputStream in = new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
        assertThrows(PriceDataException.class, () -> PriceCatalog.load(in));
    }
}
