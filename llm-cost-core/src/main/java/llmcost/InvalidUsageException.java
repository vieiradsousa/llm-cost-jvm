package llmcost;

/** Internal signal that usage counts contradict each other; surfaced as a {@link PriceFailure}. */
final class InvalidUsageException extends Exception {
    private static final long serialVersionUID = 1L;

    InvalidUsageException(String message) {
        super(message);
    }
}
