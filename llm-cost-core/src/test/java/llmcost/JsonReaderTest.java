package llmcost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JsonReaderTest {

    @Test
    void readsEveryValueType() {
        assertEquals(
                Map.of("a", Arrays.asList(new BigDecimal("1"), new BigDecimal("-0.50"), new BigDecimal("2E+3"), true, false, null),
                        "b\n\u00e9\ud83d\ude00", Map.of(), "c", List.of()),
                JsonReader.parse(" {\"a\" : [1, -0.50,2e3,true,false,null],\r\n\t\"b\\n\\u00E9\\uD83D\\ude00\":{ }, \"c\":[ ]} "));
    }

    @Test
    void keepsDecimalsExact() {
        assertEquals(new BigDecimal("0.1234567890123456789012345"), JsonReader.parse("0.1234567890123456789012345"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "01", "-", "-01", "+1", "1.", ".5", "1.e2", "1e", "1e+", "0x10", "NaN", "Infinity", "-Infinity", "1_000", "1e101",
        "1e-101", "1e999999999", "1e99999999999999999999", "\u0661"
    })
    void rejectsBadNumbers(String json) {
        assertRejected(json);
    }

    @Test
    void rejectsVeryLongNumbers() {
        assertRejected("1".repeat(101));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", " ", "{", "[", "[1", "[1,", "{\"a\"", "{\"a\":", "{\"a\":1", "{\"a\":1,", "\"abc", "\"\\", "\"\\u12", "tru", "nul", "-"
    })
    void rejectsTruncatedInput(String json) {
        assertRejected(json);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[1,]", "{\"a\":1,}", "[,1]", "{a:1}", "{'a':1}", "{1:1}", "[1 2]", "{\"a\" 1}", "[1}", "1 2", "{} x", "// c\n1",
        "True", "nullx", "\"\\x\"", "\"\\u12G4\"", "\"a\nb\"", "\"\\ud800\"", "\"\\udc00\\ud800\"", "\ufeff{}", "\u00a01"
    })
    void rejectsMalformedSyntax(String json) {
        assertRejected(json);
    }

    @Test
    void rejectsDuplicateKeysEvenWhenEscapedDifferently() {
        assertTrue(assertRejected("{\"a\":1,\"a\":1}").contains("duplicate key"));
        assertRejected("{\"a\":1,\"\\u0061\":2}");
        assertRejected("{\"a\":null,\"a\":2}");
    }

    @Test
    void limitsNestingWithoutOverflowingTheStack() {
        String deepest = "[".repeat(JsonReader.MAX_DEPTH) + "]".repeat(JsonReader.MAX_DEPTH);
        JsonReader.parse(deepest);
        assertRejected("[" + deepest + "]");
        assertRejected("[".repeat(1_000_000));
        assertRejected("{\"a\":".repeat(1_000_000));
    }

    @Test
    void rejectsInvalidUtf8() {
        assertThrows(PriceDataException.class, () -> JsonReader.parse(new byte[] {'"', (byte) 0xC3, '"'}));
        assertThrows(PriceDataException.class, () -> JsonReader.parse(new byte[] {'"', (byte) 0xC0, (byte) 0xAF, '"'}));
    }

    private static String assertRejected(String json) {
        return assertThrows(PriceDataException.class, () -> JsonReader.parse(json)).getMessage();
    }
}
