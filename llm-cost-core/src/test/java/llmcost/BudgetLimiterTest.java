package llmcost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(60)
class BudgetLimiterTest {
    private static final int THREADS = 32;

    @Test
    void settlesReleasesAndRefuses() {
        BudgetLimiter<String> budget = new BudgetLimiter<>(team -> BigDecimal.TEN);
        try (var reservation = budget.tryReserve("a", new BigDecimal(8)).orElseThrow()) {
            assertEquals(Optional.empty(), budget.tryReserve("a", new BigDecimal("2.01")));
            assertTrue(budget.tryReserve("b", BigDecimal.TEN).isPresent());
            reservation.settle(new BigDecimal(3));
        }
        assertEquals(new BudgetStatus(BigDecimal.TEN, new BigDecimal(3), BigDecimal.ZERO), budget.status("a"));
        budget.tryReserve("a", new BigDecimal(7)).orElseThrow().release();
        assertEquals(new BigDecimal(7), budget.status("a").remaining());
    }

    @Test
    void settlingTwiceIsAnErrorAndClosingTwiceIsNot() {
        BudgetLimiter<String> budget = new BudgetLimiter<>(team -> BigDecimal.TEN);
        var reservation = budget.tryReserve("a", BigDecimal.ONE).orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> reservation.settle(new BigDecimal(-1)));
        reservation.settle(BigDecimal.ONE);
        reservation.close();
        reservation.close();
        assertThrows(IllegalStateException.class, () -> reservation.settle(BigDecimal.ONE));
        assertEquals(BigDecimal.ONE, budget.status("a").spent());
        assertThrows(IllegalArgumentException.class, () -> budget.tryReserve("a", new BigDecimal(-1)));
    }

    @Test
    void recordsAnActualCostAboveTheReservation() {
        BudgetLimiter<String> budget = new BudgetLimiter<>(team -> BigDecimal.TEN);
        budget.tryReserve("a", BigDecimal.ONE).orElseThrow().settle(new BigDecimal(12));
        assertEquals(new BigDecimal(-2), budget.status("a").remaining());
        assertEquals(Optional.empty(), budget.tryReserve("a", BigDecimal.ZERO));
    }

    @Test
    void resetKeepsOpenReservations() {
        BudgetLimiter<String> budget = new BudgetLimiter<>(team -> BigDecimal.TEN);
        var open = budget.tryReserve("a", new BigDecimal(4)).orElseThrow();
        var free = budget.tryReserve("b", BigDecimal.ZERO).orElseThrow();
        budget.tryReserve("a", new BigDecimal(6)).orElseThrow().settle(new BigDecimal(6));
        budget.reset("a");
        budget.reset("b");
        assertEquals(new BigDecimal(6), budget.status("a").remaining());
        open.settle(new BigDecimal(5));
        free.settle(BigDecimal.ONE);
        assertEquals(new BigDecimal(5), budget.status("a").spent());
        assertEquals(BigDecimal.ONE, budget.status("b").spent());
    }

    @Test
    void settlesOnlyACompletePriceBelowTheReservation() {
        PriceCalculator calculator = PriceCalculator.bundled();
        Instant at = Instant.parse("2026-12-01T00:00:00Z");
        Usage usage = Usage.builder().inputTokens(1_000_000).outputTokens(1_000_000).build();

        assertCharged("12.5", calculator.calculate("openai", "gpt-4o", usage, at)); // complete
        assertCharged("20", calculator.calculate("anthropic", "claude-unknown-9", usage, at)); // no price
        assertCharged("20", calculator.calculate("azure", "mai-ds-r1:free", usage, at)); // no rates
        assertCharged("20", calculator.calculate("openai", "gpt-4o", Usage.builder().build(), at)); // lost usage
        Usage partlyPriced = Usage.builder().inputTokens(10_000_000).quantity("hologram_tokens", 1).build();
        assertCharged("25", calculator.calculate("openai", "gpt-4o", partlyPriced, at)); // partial, above the reserve
    }

    @Test
    void settlesATinyCostWithManyDecimalsByRoundingUp() {
        Usage tiny = Usage.builder().quantity("input_tokens", new BigDecimal("1E-100")).build();
        BudgetLimiter<String> budget = new BudgetLimiter<>(team -> BigDecimal.TEN);
        budget.tryReserve("a", BigDecimal.ONE).orElseThrow().settle(PriceCalculator.bundled()
                .calculate("openai", "gpt-4o", tiny, Instant.parse("2026-12-01T00:00:00Z")));
        assertEquals(0, new BigDecimal("1E-100").compareTo(budget.status("a").spent()));
    }

    private static void assertCharged(String expected, PriceResult result) {
        BudgetLimiter<String> budget = new BudgetLimiter<>(team -> new BigDecimal(100));
        try (var reservation = budget.tryReserve("a", new BigDecimal(20)).orElseThrow()) {
            reservation.settle(result);
        }
        BudgetStatus status = budget.status("a");
        assertEquals(0, new BigDecimal(expected).compareTo(status.spent()), status::toString);
        assertEquals(0, status.reserved().signum());
    }

    @Test
    void closingWithoutAnOutcomeChargesTheReservedAmount() {
        BudgetLimiter<String> budget = new BudgetLimiter<>(team -> BigDecimal.TEN);
        assertThrows(IllegalStateException.class, () -> {
            try (var reservation = budget.tryReserve("a", BigDecimal.ONE).orElseThrow()) {
                throw new IllegalStateException("model answered, then failed to price " + reservation.amount());
            }
        });
        assertEquals(new BudgetStatus(BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ZERO), budget.status("a"));
    }

    /** Exact arithmetic on these amounts takes seconds to hours, inside a map lock shared with other keys. */
    @ParameterizedTest
    @ValueSource(strings = {"1e2000000", "1e-2000000", "1e999999999", "1e-999999999", "0e-999999999"})
    void rejectsExtremeAmountsInsteadOfStalling(String text) {
        BigDecimal extreme = new BigDecimal(text);
        BudgetLimiter<String> budget = new BudgetLimiter<>(key -> key.equals("bad limit") ? extreme : BigDecimal.TEN);
        var reservation = budget.tryReserve("a", BigDecimal.ONE).orElseThrow();
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            assertThrows(IllegalArgumentException.class, () -> budget.tryReserve("a", extreme));
            assertThrows(IllegalArgumentException.class, () -> reservation.settle(extreme));
            assertThrows(IllegalArgumentException.class, () -> budget.tryReserve("bad limit", BigDecimal.ONE));
            assertThrows(IllegalArgumentException.class, () -> budget.status("bad limit"));
        });
        assertEquals(new BudgetStatus(BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ONE), budget.status("a"));
    }

    /** 32 threads race for a budget that fits exactly 100 reservations. */
    @Test
    void concurrentReservationsNeverExceedTheLimit() throws Exception {
        BudgetLimiter<String> budget = new BudgetLimiter<>(team -> BigDecimal.ONE);
        BigDecimal cost = new BigDecimal("0.01");
        AtomicInteger accepted = new AtomicInteger();
        inParallel(() -> {
            for (int i = 0; i < 1_000; i++) {
                budget.tryReserve("team", cost).ifPresent(r -> accepted.incrementAndGet());
            }
            return null;
        });
        assertEquals(100, accepted.get());
        assertEquals(0, budget.status("team").remaining().signum());
    }

    /** Mixed settle, close and refuse on a few keys; observers must never see spent + reserved above the limit. */
    @Test
    void concurrentMixedUseKeepsTheBooksExact() throws Exception {
        BigDecimal limit = new BigDecimal(5);
        BudgetLimiter<Integer> budget = new BudgetLimiter<>(key -> limit);
        List<Future<BigDecimal[]>> results = inParallel(() -> {
            BigDecimal[] settled = {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
            ThreadLocalRandom random = ThreadLocalRandom.current();
            for (int i = 0; i < 2_000; i++) {
                int key = random.nextInt(3);
                BigDecimal estimate = BigDecimal.valueOf(random.nextInt(1, 100), 3);
                try (var reservation = budget.tryReserve(key, estimate).orElse(null)) {
                    assertTrue(budget.status(key).remaining().signum() >= 0, "overspent");
                    if (reservation != null && random.nextInt(4) == 0) {
                        reservation.release();
                    } else if (reservation != null) {
                        BigDecimal actual = estimate.multiply(new BigDecimal("0.5"));
                        reservation.settle(actual);
                        settled[key] = settled[key].add(actual);
                    }
                }
            }
            return settled;
        });
        for (int key = 0; key < 3; key++) {
            BigDecimal expected = BigDecimal.ZERO;
            for (Future<BigDecimal[]> result : results) {
                expected = expected.add(result.get()[key]);
            }
            BudgetStatus status = budget.status(key);
            assertEquals(0, expected.compareTo(status.spent()));
            assertEquals(0, status.reserved().signum());
            assertTrue(status.spent().compareTo(limit) <= 0);
        }
    }

    /** Only one of many racing settle and close calls on the same reservation may take effect. */
    @Test
    void racingSettlementsCountOnce() throws Exception {
        BudgetLimiter<String> budget = new BudgetLimiter<>(team -> BigDecimal.TEN);
        var reservation = budget.tryReserve("a", BigDecimal.ONE).orElseThrow();
        AtomicInteger settled = new AtomicInteger();
        inParallel(() -> {
            try {
                reservation.settle(BigDecimal.ONE);
                settled.incrementAndGet();
            } catch (IllegalStateException alreadySettled) {
                // Expected in all threads but one.
            }
            return null;
        });
        assertEquals(1, settled.get());
        assertEquals(new BudgetStatus(BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ZERO), budget.status("a"));
    }

    private static <T> List<Future<T>> inParallel(Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            for (Future<T> future : futures) {
                future.get();
            }
            return futures;
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
}
