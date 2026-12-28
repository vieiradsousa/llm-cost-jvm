package llmcost;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * What one API call consumed, keyed by genai-prices usage keys.
 *
 * <p><strong>Totals include their parts.</strong> {@code input_tokens} is the total including cached and audio
 * tokens, and {@code output_tokens} includes reasoning tokens.
 *
 * <p><strong>Anthropic's {@code input_tokens} is not that total</strong>: it leaves out cached tokens. Passing it to
 * {@link Builder#inputTokens(long)} gives a price that is too low, and nothing can detect it. Use
 * {@link Builder#inputTokensExcludingCache(long, long, long)} instead.
 */
public final class Usage {
    private static final BigDecimal LIMIT = BigDecimal.valueOf(1_000_000_000_000_000_000L);
    static final int MAX_SCALE = 100;

    private final Map<String, BigDecimal> quantities;

    private Usage(Map<String, BigDecimal> quantities) {
        this.quantities = Collections.unmodifiableMap(quantities);
    }

    /**
     * Starts an empty usage.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns the reported quantities.
     *
     * @return an unmodifiable map from usage key to quantity, in the order they were set
     */
    public Map<String, BigDecimal> quantities() {
        return quantities;
    }

    /** Whether exact arithmetic on the value stays cheap: from 0 to 10^18 with at most 100 decimal places. */
    static boolean isInRange(BigDecimal value) {
        return value.signum() >= 0 && value.compareTo(LIMIT) <= 0 && value.scale() <= MAX_SCALE;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Usage usage && quantities.equals(usage.quantities);
    }

    @Override
    public int hashCode() {
        return quantities.hashCode();
    }

    @Override
    public String toString() {
        return "Usage" + quantities;
    }

    /** Builds a {@link Usage}. Setting the same key twice keeps the last value. */
    public static final class Builder {
        private final Map<String, BigDecimal> quantities = new LinkedHashMap<>();

        private Builder() {
        }

        /**
         * Sets total input tokens, <strong>including cached tokens</strong>, audio and image input tokens. Do not
         * pass Anthropic's {@code input_tokens} here, which leaves out cached tokens: use
         * {@link #inputTokensExcludingCache(long, long, long)}.
         *
         * @param count the token count
         * @return this builder
         */
        public Builder inputTokens(long count) {
            return quantity("input_tokens", count);
        }

        /**
         * Sets input tokens from an API that reports uncached and cached tokens separately, as Anthropic's does. It
         * sets the input total to the sum of all three, and the cache reads and writes.
         *
         * <p>For Anthropic, pass {@code input_tokens}, {@code cache_read_input_tokens} and
         * {@code cache_creation_input_tokens}. The last one covers both cache lifetimes, so if
         * {@code cache_creation.ephemeral_1h_input_tokens} is present, also pass that to
         * {@link #cacheWrite1hTokens(long)}: one-hour writes have their own rate.
         *
         * @param uncached input tokens neither read from nor written to the cache
         * @param cacheRead input tokens read from the cache
         * @param cacheWrite input tokens written to the cache, whatever their lifetime
         * @return this builder
         * @throws IllegalArgumentException if a count is negative or out of range
         */
        public Builder inputTokensExcludingCache(long uncached, long cacheRead, long cacheWrite) {
            if (uncached < 0) {
                throw new IllegalArgumentException("Uncached input tokens must not be negative: " + uncached);
            }
            cacheReadTokens(cacheRead);
            cacheWriteTokens(cacheWrite);
            return quantity("input_tokens", BigDecimal.valueOf(uncached)
                    .add(BigDecimal.valueOf(cacheRead))
                    .add(BigDecimal.valueOf(cacheWrite)));
        }

        /**
         * Sets total output tokens, including reasoning and audio output tokens.
         *
         * @param count the token count
         * @return this builder
         */
        public Builder outputTokens(long count) {
            return quantity("output_tokens", count);
        }

        /**
         * Sets input tokens read from the provider's cache. They are part of the input total.
         *
         * @param count the token count
         * @return this builder
         */
        public Builder cacheReadTokens(long count) {
            return quantity("cache_read_tokens", count);
        }

        /**
         * Sets all input tokens written to the provider's cache, whatever their lifetime. They are part of the
         * input total.
         *
         * @param count the token count
         * @return this builder
         */
        public Builder cacheWriteTokens(long count) {
            return quantity("cache_write_tokens", count);
        }

        /**
         * Sets input tokens written to a one-hour cache. They are part of {@link #cacheWriteTokens(long)}.
         *
         * @param count the token count
         * @return this builder
         */
        public Builder cacheWrite1hTokens(long count) {
            return quantity("cache_write_1h_tokens", count);
        }

        /**
         * Sets audio input tokens. They are part of the input total.
         *
         * @param count the token count
         * @return this builder
         */
        public Builder inputAudioTokens(long count) {
            return quantity("input_audio_tokens", count);
        }

        /**
         * Sets audio input tokens read from the cache. They are part of both {@link #cacheReadTokens(long)} and
         * {@link #inputAudioTokens(long)}.
         *
         * @param count the token count
         * @return this builder
         */
        public Builder cacheAudioReadTokens(long count) {
            return quantity("cache_audio_read_tokens", count);
        }

        /**
         * Sets audio output tokens. They are part of the output total.
         *
         * @param count the token count
         * @return this builder
         */
        public Builder outputAudioTokens(long count) {
            return quantity("output_audio_tokens", count);
        }

        /**
         * Sets reasoning tokens. They are part of the output total.
         *
         * @param count the token count
         * @return this builder
         */
        public Builder outputReasoningTokens(long count) {
            return quantity("output_reasoning_tokens", count);
        }

        /**
         * Sets the number of web searches the provider ran.
         *
         * @param count the search count
         * @return this builder
         */
        public Builder webSearches(long count) {
            return quantity("web_searches", count);
        }

        /**
         * Sets any quantity by its genai-prices usage key, for example {@code input_image_tokens}. A key the price
         * data does not know is reported in {@link Price#unpriced()}.
         *
         * @param usageKey the usage key
         * @param quantity the quantity
         * @return this builder
         * @throws IllegalArgumentException if the quantity is negative, or the key is {@code requests}: one
         *     calculation is always one request
         */
        public Builder quantity(String usageKey, long quantity) {
            return quantity(usageKey, BigDecimal.valueOf(quantity));
        }

        /**
         * Sets a possibly fractional quantity, for example {@code input_audio_seconds}.
         *
         * @param usageKey the usage key
         * @param quantity the quantity, from 0 up to 10^18, with at most 100 decimal places
         * @return this builder
         * @throws IllegalArgumentException if the quantity is out of range, or the key is {@code requests}
         * @see #quantity(String, long)
         */
        public Builder quantity(String usageKey, BigDecimal quantity) {
            Objects.requireNonNull(usageKey, "usageKey");
            if (usageKey.equals(UnitRegistry.REQUESTS)) {
                throw new IllegalArgumentException("'requests' cannot be set: one calculation is one request");
            }
            if (!isInRange(quantity)) {
                throw new IllegalArgumentException("Quantity out of range for " + usageKey);
            }
            quantities.put(usageKey, quantity);
            return this;
        }

        /**
         * Creates the usage.
         *
         * @return an immutable usage
         */
        public Usage build() {
            return new Usage(new LinkedHashMap<>(quantities));
        }
    }
}
