package llmcost;

/** The outcome of a calculation: a {@link Price}, or a {@link PriceFailure} saying why there is none. */
public sealed interface PriceResult permits Price, PriceFailure {

    /**
     * Returns the price or throws.
     *
     * @return the price
     * @throws IllegalStateException if this is a {@link PriceFailure}
     */
    Price orElseThrow();
}
