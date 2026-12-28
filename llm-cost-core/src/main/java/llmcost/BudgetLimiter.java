package llmcost;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * A thread-safe spending limit per key, such as a team, tenant or feature.
 *
 * <p>Reserve an upper bound before the call and settle the actual cost after it. The sum of settled and reserved
 * amounts never exceeds the limit through {@link #tryReserve}, however many threads compete. Spending can exceed the
 * limit only if a call costs more than was reserved for it, so reserve the worst case.
 *
 * <p>State is held in this object only: it is not shared between processes and is lost on restart. A key with settled
 * costs keeps its entry until {@link #reset}, so use keys from a bounded set or reset them.
 *
 * <p>Limits, reservations and costs must be from 0 to 10^18 with at most 100 decimal places.
 *
 * @param <K> the key type, which needs {@code equals} and {@code hashCode}
 */
public final class BudgetLimiter<K> {
    private static final State EMPTY = new State(BigDecimal.ZERO, BigDecimal.ZERO);

    private final Function<? super K, BigDecimal> limits;
    private final ConcurrentMap<K, State> states = new ConcurrentHashMap<>();

    /**
     * Creates a limiter.
     *
     * @param limits returns the limit in USD for a key. It is called on every reservation, so limits can change over
     *     time. It must not return null.
     */
    public BudgetLimiter(Function<? super K, BigDecimal> limits) {
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    /**
     * Reserves an amount if it still fits.
     *
     * @param key the budget key
     * @param amount the most the call can cost, in USD
     * @return the reservation, or empty if it would exceed the limit
     * @throws IllegalArgumentException if the amount or the limit is negative or out of range
     */
    public Optional<Reservation> tryReserve(K key, BigDecimal amount) {
        requireInRange(amount);
        BigDecimal limit = limitFor(key);
        boolean[] accepted = new boolean[1];
        states.compute(key, (k, old) -> {
            State state = old == null ? EMPTY : old;
            BigDecimal reserved = state.reserved().add(amount);
            accepted[0] = state.spent().add(reserved).compareTo(limit) <= 0;
            return accepted[0] ? new State(state.spent(), reserved) : old;
        });
        return accepted[0] ? Optional.of(new Reservation(key, amount)) : Optional.empty();
    }

    /**
     * Returns the current state of a key.
     *
     * @param key the budget key
     * @return its limit, spent and reserved amounts
     */
    public BudgetStatus status(K key) {
        State state = states.getOrDefault(key, EMPTY);
        return new BudgetStatus(limitFor(key), state.spent(), state.reserved());
    }

    /**
     * Sets the spent amount of a key to zero, for example when a new month starts. Open reservations stay open and
     * count against the new period when they are settled. A reservation that was never settled, released or closed
     * therefore keeps holding its amount: this method does not recover it.
     *
     * @param key the budget key
     */
    public void reset(K key) {
        states.computeIfPresent(key, (k, state) ->
                state.reserved().signum() == 0 ? null : new State(BigDecimal.ZERO, state.reserved()));
    }

    private BigDecimal limitFor(K key) {
        BigDecimal limit = limits.apply(Objects.requireNonNull(key, "key"));
        return requireInRange(Objects.requireNonNull(limit, "limits returned null"));
    }

    private static BigDecimal requireInRange(BigDecimal amount) {
        if (!Usage.isInRange(amount)) {
            throw new IllegalArgumentException("Amount is negative or out of range: " + amount);
        }
        return amount;
    }

    private record State(BigDecimal spent, BigDecimal reserved) {
    }

    /**
     * An amount set aside for one call. Use it in a try-with-resources block and settle it with the result. Closing it
     * without settling charges the full reserved amount, because the call may have been billed. If you know it was not
     * billed, call {@link #release()}.
     *
     * <p>A reservation that is never settled, released or closed holds its amount for the life of the limiter.
     */
    public final class Reservation implements AutoCloseable {
        private final K key;
        private final BigDecimal amount;
        private final AtomicBoolean open = new AtomicBoolean(true);

        private Reservation(K key, BigDecimal amount) {
            this.key = key;
            this.amount = amount;
        }

        /**
         * Returns the reserved amount.
         *
         * @return the amount in USD
         */
        public BigDecimal amount() {
            return amount;
        }

        /**
         * Settles with a calculated price. If it is not {@linkplain Price#isComplete() complete}, or there is no price,
         * the cost is unknown and the reserved amount is charged, or the partial total if that is higher.
         *
         * @param result the outcome of the calculation, including failures
         * @throws IllegalStateException if this reservation was already settled, released or closed
         */
        public void settle(PriceResult result) {
            Objects.requireNonNull(result, "result");
            if (!(result instanceof Price price)) {
                settle(amount);
                return;
            }
            BigDecimal cost = price.totalCost();
            if (cost.scale() > Usage.MAX_SCALE) {
                cost = cost.setScale(Usage.MAX_SCALE, RoundingMode.CEILING);
            }
            settle(price.isComplete() ? cost : cost.max(amount));
        }

        /**
         * Replaces the reservation with the actual cost, which is recorded even if it exceeds the reservation or
         * the limit.
         *
         * @param actualCost the cost in USD
         * @throws IllegalArgumentException if the cost is negative or out of range; the reservation stays open
         * @throws IllegalStateException if this reservation was already settled, released or closed
         */
        public void settle(BigDecimal actualCost) {
            requireInRange(actualCost);
            if (!open.compareAndSet(true, false)) {
                throw new IllegalStateException("Reservation was already settled, released or closed");
            }
            finish(actualCost);
        }

        /**
         * Gives the whole amount back. Only for calls that you know were not billed, such as a refused connection.
         *
         * @throws IllegalStateException if this reservation was already settled, released or closed
         */
        public void release() {
            settle(BigDecimal.ZERO);
        }

        /** Charges the full reserved amount, unless this reservation was already settled, released or closed. */
        @Override
        public void close() {
            if (open.compareAndSet(true, false)) {
                finish(amount);
            }
        }

        private void finish(BigDecimal cost) {
            states.compute(key, (k, old) -> {
                State state = old == null ? EMPTY : old;
                BigDecimal spent = state.spent().add(cost);
                BigDecimal reserved = state.reserved().subtract(amount);
                return spent.signum() == 0 && reserved.signum() == 0 ? null : new State(spent, reserved);
            });
        }
    }
}
