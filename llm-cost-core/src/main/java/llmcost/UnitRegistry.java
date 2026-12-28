package llmcost;

import java.util.HashMap;
import java.util.Map;

/** Units indexed by usage key, price key and dimensions. */
final class UnitRegistry {
    /** The one unit that is not reported in {@link Usage}: every calculation is one request. */
    static final String REQUESTS = "requests";

    final Map<String, Unit> byUsageKey;
    final Map<String, Unit> byPriceKey = new HashMap<>();
    final Map<Map<String, String>, Unit> byDimensions = new HashMap<>();

    UnitRegistry(Map<String, Unit> units) {
        byUsageKey = units;
        for (Unit unit : units.values()) {
            if (byPriceKey.put(unit.priceKey(), unit) != null) {
                throw new PriceDataException("Duplicate price_key in units: " + unit.priceKey());
            }
            if (byDimensions.put(unit.dimensions(), unit) != null) {
                throw new PriceDataException("Duplicate dimensions in units: " + unit.usageKey());
            }
        }
    }
}
