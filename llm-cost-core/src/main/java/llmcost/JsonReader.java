package llmcost;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A strict RFC 8259 reader for price data. Objects become {@code LinkedHashMap}, arrays {@code ArrayList},
 * numbers {@code BigDecimal}. Duplicate keys, trailing data, malformed UTF-8, unpaired surrogates, nesting
 * deeper than {@link #MAX_DEPTH} and extreme numbers are rejected.
 */
final class JsonReader {
    static final int MAX_DEPTH = 64;
    private static final int MAX_NUMBER_LENGTH = 100;
    private static final int MAX_EXPONENT = 100;

    private final String text;
    private int pos;

    private JsonReader(String text) {
        this.text = text;
    }

    static Object parse(byte[] utf8) {
        try {
            return parse(StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(utf8))
                    .toString());
        } catch (CharacterCodingException e) {
            throw new PriceDataException("Invalid JSON: input is not valid UTF-8", e);
        }
    }

    static Object parse(String text) {
        JsonReader reader = new JsonReader(text);
        reader.skipWhitespace();
        Object value = reader.readValue(1);
        reader.skipWhitespace();
        if (reader.pos != text.length()) {
            throw reader.error("unexpected data after the document");
        }
        return value;
    }

    private Object readValue(int depth) {
        if (depth > MAX_DEPTH) {
            throw error("nesting deeper than " + MAX_DEPTH);
        }
        char c = peek();
        return switch (c) {
            case '{' -> readObject(depth);
            case '[' -> readArray(depth);
            case '"' -> readString();
            case 't' -> readLiteral("true", Boolean.TRUE);
            case 'f' -> readLiteral("false", Boolean.FALSE);
            case 'n' -> readLiteral("null", null);
            default -> {
                if (c == '-' || isDigit(c)) {
                    yield readNumber();
                }
                throw error("unexpected character");
            }
        };
    }

    private Map<String, Object> readObject(int depth) {
        Map<String, Object> object = new LinkedHashMap<>();
        pos++;
        skipWhitespace();
        if (peek() == '}') {
            pos++;
            return object;
        }
        while (true) {
            if (peek() != '"') {
                throw error("expected an object key");
            }
            String key = readString();
            if (object.containsKey(key)) {
                throw error("duplicate key \"" + key + "\"");
            }
            skipWhitespace();
            if (peek() != ':') {
                throw error("expected ':'");
            }
            pos++;
            skipWhitespace();
            object.put(key, readValue(depth + 1));
            skipWhitespace();
            char c = peek();
            if (c != ',' && c != '}') {
                throw error("expected ',' or '}'");
            }
            pos++;
            if (c == '}') {
                return object;
            }
            skipWhitespace();
        }
    }

    private List<Object> readArray(int depth) {
        List<Object> array = new ArrayList<>();
        pos++;
        skipWhitespace();
        if (peek() == ']') {
            pos++;
            return array;
        }
        while (true) {
            array.add(readValue(depth + 1));
            skipWhitespace();
            char c = peek();
            if (c != ',' && c != ']') {
                throw error("expected ',' or ']'");
            }
            pos++;
            if (c == ']') {
                return array;
            }
            skipWhitespace();
        }
    }

    private String readString() {
        pos++;
        StringBuilder out = new StringBuilder();
        while (true) {
            char c = peek();
            pos++;
            if (c == '"') {
                break;
            }
            if (c < 0x20) {
                throw error("unescaped control character in string");
            }
            out.append(c == '\\' ? readEscape() : c);
        }
        for (int i = 0; i < out.length(); i++) {
            char c = out.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < out.length() && Character.isLowSurrogate(out.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(c)) {
                throw error("unpaired surrogate in string");
            }
        }
        return out.toString();
    }

    private char readEscape() {
        char c = peek();
        pos++;
        return switch (c) {
            case '"', '\\', '/' -> c;
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'u' -> {
                int value = 0;
                for (int i = 0; i < 4; i++) {
                    char hex = peek();
                    int digit = hex < 0x80 ? Character.digit(hex, 16) : -1;
                    if (digit < 0) {
                        throw error("invalid unicode escape");
                    }
                    value = value * 16 + digit;
                    pos++;
                }
                yield (char) value;
            }
            default -> throw error("invalid escape");
        };
    }

    private BigDecimal readNumber() {
        int start = pos;
        if (peek() == '-') {
            pos++;
        }
        if (peek() == '0') {
            pos++;
        } else {
            readDigits();
        }
        if (pos < text.length() && text.charAt(pos) == '.') {
            pos++;
            readDigits();
        }
        if (pos < text.length() && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
            pos++;
            char sign = peek();
            if (sign == '+' || sign == '-') {
                pos++;
            }
            int exponentStart = pos;
            readDigits();
            if (pos - exponentStart > 9 || Integer.parseInt(text, exponentStart, pos, 10) > MAX_EXPONENT) {
                throw error("number exponent is out of range");
            }
        }
        if (pos - start > MAX_NUMBER_LENGTH) {
            throw error("number is too long");
        }
        return new BigDecimal(text.substring(start, pos));
    }

    private void readDigits() {
        if (!isDigit(peek())) {
            throw error("malformed number");
        }
        while (pos < text.length() && isDigit(text.charAt(pos))) {
            pos++;
        }
    }

    private Object readLiteral(String literal, Object value) {
        if (!text.startsWith(literal, pos)) {
            throw error("unexpected token");
        }
        pos += literal.length();
        return value;
    }

    private void skipWhitespace() {
        while (pos < text.length() && " \t\r\n".indexOf(text.charAt(pos)) >= 0) {
            pos++;
        }
    }

    private char peek() {
        if (pos >= text.length()) {
            throw error("unexpected end of input");
        }
        return text.charAt(pos);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private PriceDataException error(String message) {
        return new PriceDataException("Invalid JSON at character " + pos + ": " + message);
    }
}
