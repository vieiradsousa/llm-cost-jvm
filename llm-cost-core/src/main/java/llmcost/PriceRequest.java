package llmcost;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** A calculation with the less common inputs: provider API URL and request context. */
public final class PriceRequest {
    final String model;
    final Usage usage;
    final String provider;
    final String providerApiUrl;
    final Instant at;
    final Map<String, String> context;

    private PriceRequest(Builder builder) {
        this.model = builder.model;
        this.usage = builder.usage;
        this.provider = builder.provider;
        this.providerApiUrl = builder.providerApiUrl;
        this.at = builder.at == null ? Instant.now() : builder.at;
        this.context = Map.copyOf(builder.context);
    }

    /**
     * Starts a request.
     *
     * @param model the model reference as sent to or returned by the provider
     * @param usage what the call consumed
     * @return a new builder
     */
    public static Builder builder(String model, Usage usage) {
        return new Builder(model, usage);
    }

    /** Builds a {@link PriceRequest}. */
    public static final class Builder {
        private final String model;
        private final Usage usage;
        private final Map<String, String> context = new HashMap<>();
        private String provider;
        private String providerApiUrl;
        private Instant at;

        private Builder(String model, Usage usage) {
            this.model = Objects.requireNonNull(model, "model");
            this.usage = Objects.requireNonNull(usage, "usage");
        }

        /**
         * Sets the provider id, for example {@code openai}. It takes precedence over the API URL.
         *
         * @param provider the provider id, or null to use the URL or infer it from the model
         * @return this builder
         */
        public Builder provider(String provider) {
            this.provider = provider;
            return this;
        }

        /**
         * Sets the URL the request was sent to, used to find the provider. The URL is only matched locally.
         *
         * @param providerApiUrl the URL, or null
         * @return this builder
         */
        public Builder providerApiUrl(String providerApiUrl) {
            this.providerApiUrl = providerApiUrl;
            return this;
        }

        /**
         * Sets when the request was made, which selects dated and time-of-day prices.
         *
         * @param at the request time, or null for the time {@link #build()} is called
         * @return this builder
         */
        public Builder at(Instant at) {
            this.at = at;
            return this;
        }

        /**
         * Adds a request property that selects a price variant, for example {@code processing=batch} or
         * {@code service_tier=flex}. Matching is exact and case-sensitive. If nothing matches, the result is the
         * standard price with {@link Price#contextIgnored()} set, and it is not complete. If a variant matches, any
         * further properties it does not mention are not reported.
         *
         * @param key the property name
         * @param value the property value
         * @return this builder
         */
        public Builder context(String key, String value) {
            context.put(key, value);
            return this;
        }

        /**
         * Creates the request.
         *
         * @return an immutable request
         */
        public PriceRequest build() {
            return new PriceRequest(this);
        }
    }
}
