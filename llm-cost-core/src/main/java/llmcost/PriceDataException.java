package llmcost;

/** Thrown when a price data file is malformed or has a structure this library does not understand. */
public final class PriceDataException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    PriceDataException(String message) {
        super(message);
    }

    PriceDataException(String message, Throwable cause) {
        super(message, cause);
    }
}
