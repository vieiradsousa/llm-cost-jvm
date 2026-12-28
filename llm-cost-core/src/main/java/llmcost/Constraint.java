package llmcost;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;

/** When a price applies. All comparisons are in UTC. */
sealed interface Constraint {

    boolean isActive(Instant at);

    /** Active from midnight UTC of {@code start}. */
    record StartDate(LocalDate start) implements Constraint {
        @Override
        public boolean isActive(Instant at) {
            return !LocalDate.ofInstant(at, ZoneOffset.UTC).isBefore(start);
        }
    }

    /** Active daily in {@code [start, end)}; wraps past midnight when {@code end} is before {@code start}. */
    record TimeOfDay(LocalTime start, LocalTime end) implements Constraint {
        @Override
        public boolean isActive(Instant at) {
            LocalTime time = LocalTime.ofInstant(at, ZoneOffset.UTC);
            boolean afterStart = !time.isBefore(start);
            boolean beforeEnd = time.isBefore(end);
            return end.isBefore(start) ? afterStart || beforeEnd : afterStart && beforeEnd;
        }
    }
}
