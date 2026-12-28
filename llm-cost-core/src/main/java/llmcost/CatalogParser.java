package llmcost;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Turns parsed JSON into providers and units. Unknown extra fields are ignored so newer files still load, but an
 * unknown rule or constraint is an error because ignoring it would change prices.
 */
final class CatalogParser {
    /** Closest match to Python's {@code re} defaults: Unicode {@code \d}, and only {@code \n} ends a line. */
    static final int REGEX_FLAGS = Pattern.UNICODE_CHARACTER_CLASS | Pattern.UNIX_LINES;

    private CatalogParser() {
    }

    record Parsed(List<Provider> providers, UnitRegistry units) {
    }

    /** {@code fallbackUnits} supplies the units when the file is a bare provider array (upstream v1 and v2). */
    static Parsed parse(byte[] json, Supplier<UnitRegistry> fallbackUnits) {
        Object root = JsonReader.parse(json);
        List<?> rawProviders;
        UnitRegistry units;
        if (root instanceof List<?> list) {
            rawProviders = list;
            units = fallbackUnits.get();
        } else if (root instanceof Map<?, ?> map && map.containsKey("units")) {
            rawProviders = list(map, "providers", "file");
            units = units(object(map.get("units"), "units"));
        } else {
            throw new PriceDataException("Expected a provider array, or an object with units and providers");
        }
        List<Provider> providers = new ArrayList<>();
        for (Object raw : rawProviders) {
            providers.add(provider(object(raw, "provider")));
        }
        return new Parsed(List.copyOf(providers), units);
    }

    private static UnitRegistry units(Map<?, ?> raw) {
        Map<String, Unit> units = new LinkedHashMap<>();
        raw.forEach((key, value) -> {
            String usageKey = (String) key;
            Map<?, ?> unit = object(value, usageKey);
            BigDecimal per = number(unit.get("per"), usageKey + ".per");
            if (per.signum() <= 0) {
                throw new PriceDataException(usageKey + ".per must be positive");
            }
            String priceKey = unit.get("price_key") == null ? usageKey : string(unit, "price_key", usageKey);
            units.put(usageKey, new Unit(usageKey, priceKey, per, stringMap(unit.get("dimensions"), usageKey)));
        });
        return new UnitRegistry(units);
    }

    private static Provider provider(Map<?, ?> raw) {
        String id = string(raw, "id", "provider");
        List<Model> models = new ArrayList<>();
        for (Object model : list(raw, "models", id)) {
            models.add(model(object(model, id + " model"), id));
        }
        List<String> fallbacks = new ArrayList<>();
        if (raw.get("fallback_model_providers") != null) {
            for (Object fallback : list(raw, "fallback_model_providers", id)) {
                fallbacks.add(string(fallback, id + ".fallback_model_providers"));
            }
        }
        return new Provider(
                id,
                regex(string(raw, "api_pattern", id), id),
                optionalRule(raw.get("model_match"), id),
                optionalRule(raw.get("provider_match"), id),
                List.copyOf(fallbacks),
                List.copyOf(models));
    }

    private static Model model(Map<?, ?> raw, String providerId) {
        String id = string(raw, "id", providerId + " model");
        String where = providerId + "/" + id;
        List<Model.DatedPrices> prices = new ArrayList<>();
        if (raw.get("prices") instanceof List<?> dated) {
            for (Object entry : dated) {
                prices.add(datedPrices(object(entry, where + ".prices"), where));
            }
            if (prices.isEmpty()) {
                throw new PriceDataException(where + ".prices must not be an empty list");
            }
        } else {
            prices.add(new Model.DatedPrices(null, rates(raw.get("prices"), where)));
        }
        List<Model.Variant> variants = new ArrayList<>();
        if (raw.get("price_variants") != null) {
            for (Object entry : list(raw, "price_variants", where)) {
                Map<?, ?> variant = object(entry, where + ".price_variants");
                Map<String, String> when = stringMap(variant.get("when"), where + ".when");
                if (when.isEmpty()) {
                    throw new PriceDataException(where + ": price variant needs at least one 'when' value");
                }
                variants.add(new Model.Variant(when, datedPrices(variant, where)));
            }
        }
        return new Model(id, rule(raw.get("match"), where), List.copyOf(prices), List.copyOf(variants));
    }

    private static Model.DatedPrices datedPrices(Map<?, ?> raw, String where) {
        return new Model.DatedPrices(constraint(raw.get("constraint"), where), rates(raw.get("prices"), where));
    }

    private static Constraint constraint(Object raw, String where) {
        if (raw == null) {
            return null;
        }
        Map<?, ?> map = object(raw, where + ".constraint");
        try {
            if (map.containsKey("start_date")) {
                return new Constraint.StartDate(LocalDate.parse(string(map, "start_date", where)));
            }
            if (map.containsKey("start_time") && map.containsKey("end_time")) {
                return new Constraint.TimeOfDay(
                        utcTime(string(map, "start_time", where)), utcTime(string(map, "end_time", where)));
            }
        } catch (DateTimeException e) {
            throw new PriceDataException(where + ": invalid date or time in constraint", e);
        }
        throw new PriceDataException(where + ": unknown constraint " + map.keySet());
    }

    /** Times without an offset are UTC. */
    private static LocalTime utcTime(String text) {
        TemporalAccessor time = DateTimeFormatter.ISO_TIME.parseBest(text, OffsetTime::from, LocalTime::from);
        return time instanceof OffsetTime offset
                ? offset.withOffsetSameInstant(ZoneOffset.UTC).toLocalTime()
                : (LocalTime) time;
    }

    private static Map<String, Rate> rates(Object raw, String where) {
        Map<String, Rate> rates = new LinkedHashMap<>();
        object(raw, where + ".prices").forEach((key, value) -> {
            if (value != null) {
                rates.put((String) key, rate(value, where + "." + key));
            }
        });
        return rates;
    }

    private static Rate rate(Object raw, String where) {
        if (!(raw instanceof Map<?, ?> tiered)) {
            return new Rate(price(raw, where), List.of());
        }
        List<Rate.Tier> tiers = new ArrayList<>();
        for (Object entry : list(tiered, "tiers", where)) {
            Map<?, ?> tier = object(entry, where + ".tiers");
            tiers.add(new Rate.Tier(price(tier.get("start"), where), price(tier.get("price"), where)));
        }
        tiers.sort(Comparator.comparing(Rate.Tier::start));
        return new Rate(price(tiered.get("base"), where), List.copyOf(tiers));
    }

    private static BigDecimal price(Object raw, String where) {
        BigDecimal value = number(raw, where);
        if (value.signum() < 0) {
            throw new PriceDataException(where + " must not be negative");
        }
        return value;
    }

    private static MatchRule optionalRule(Object raw, String where) {
        return raw == null ? null : rule(raw, where);
    }

    private static MatchRule rule(Object raw, String where) {
        Map<?, ?> map = object(raw, where + " match rule");
        if (map.size() != 1) {
            throw new PriceDataException(where + ": a match rule needs exactly one key, got " + map.keySet());
        }
        String kind = (String) map.keySet().iterator().next();
        return switch (kind) {
            case "starts_with" -> new MatchRule.StartsWith(lower(string(map, kind, where)));
            case "ends_with" -> new MatchRule.EndsWith(lower(string(map, kind, where)));
            case "contains" -> new MatchRule.Contains(lower(string(map, kind, where)));
            case "equals" -> new MatchRule.Equal(lower(string(map, kind, where)));
            case "regex" -> new MatchRule.Regex(regex(string(map, kind, where), where));
            case "or" -> new MatchRule.Or(rules(map, kind, where));
            case "and" -> new MatchRule.And(rules(map, kind, where));
            default -> throw new PriceDataException(where + ": unknown match rule '" + kind + "'");
        };
    }

    private static List<MatchRule> rules(Map<?, ?> map, String kind, String where) {
        List<MatchRule> rules = new ArrayList<>();
        for (Object entry : list(map, kind, where)) {
            rules.add(rule(entry, where));
        }
        return List.copyOf(rules);
    }

    private static Pattern regex(String pattern, String where) {
        try {
            return Pattern.compile(pattern, REGEX_FLAGS);
        } catch (PatternSyntaxException e) {
            throw new PriceDataException(where + ": invalid regex " + pattern, e);
        }
    }

    static String lower(String text) {
        return text.toLowerCase(Locale.ROOT);
    }

    private static Map<?, ?> object(Object raw, String where) {
        if (raw instanceof Map<?, ?> map) {
            return map;
        }
        throw new PriceDataException(where + " must be an object");
    }

    private static List<?> list(Map<?, ?> map, String key, String where) {
        if (map.get(key) instanceof List<?> list) {
            return list;
        }
        throw new PriceDataException(where + "." + key + " must be an array");
    }

    private static String string(Map<?, ?> map, String key, String where) {
        return string(map.get(key), where + "." + key);
    }

    private static String string(Object raw, String where) {
        if (raw instanceof String text) {
            return text;
        }
        throw new PriceDataException(where + " must be a string");
    }

    private static BigDecimal number(Object raw, String where) {
        if (raw instanceof BigDecimal number) {
            return number;
        }
        throw new PriceDataException(where + " must be a number");
    }

    private static Map<String, String> stringMap(Object raw, String where) {
        Map<String, String> result = new LinkedHashMap<>();
        object(raw, where).forEach((key, value) -> result.put((String) key, string(value, where + "." + key)));
        return Map.copyOf(result);
    }
}
