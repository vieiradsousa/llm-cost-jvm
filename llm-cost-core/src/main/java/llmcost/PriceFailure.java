package llmcost;

/**
 * No price could be calculated. This is never represented as a zero price.
 *
 * @param reason the category, safe to use as a metric tag
 * @param message details, which may contain the caller's model or provider reference
 */
public record PriceFailure(Reason reason, String message) implements PriceResult {

    /** Why there is no price. */
    public enum Reason {
        /** No provider matches the given id or URL, or none could be inferred from the model. */
        UNKNOWN_PROVIDER,
        /** The provider is known but has no matching model. */
        UNKNOWN_MODEL,
        /** The usage contradicts itself, for example more cached input tokens than input tokens. */
        INVALID_USAGE,
        /** The model's rates are inconsistent, for example a cached rate without an input rate. */
        INVALID_PRICE_DATA
    }

    @Override
    public Price orElseThrow() {
        throw new IllegalStateException(reason + ": " + message);
    }
}
