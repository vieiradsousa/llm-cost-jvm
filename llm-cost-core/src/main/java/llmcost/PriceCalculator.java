package llmcost;

import static llmcost.PriceFailure.Reason.INVALID_PRICE_DATA;
import static llmcost.PriceFailure.Reason.INVALID_USAGE;
import static llmcost.PriceFailure.Reason.UNKNOWN_MODEL;
import static llmcost.PriceFailure.Reason.UNKNOWN_PROVIDER;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/**
 * Prices LLM API calls in-process. Immutable and thread-safe.
 *
 * <p>Matching and arithmetic follow the genai-prices Python package. Results are estimates: they do not know about
 * negotiated discounts, credits or taxes.
 */
public final class PriceCalculator {
    /** Python's default decimal context: 28 digits, half-even. */
    private static final MathContext DECIMAL = new MathContext(28, RoundingMode.HALF_EVEN);
    private static final Pattern COMPACT_DATE = Pattern.compile(
            "-(20\\d{2})(0[1-9]|1[0-2])(0[1-9]|[12]\\d|3[01])(?=-|:|$)", CatalogParser.REGEX_FLAGS);
    private static final Set<String> GROQ_WHISPER = Set.of("whisper-large-v3", "whisper-large-v3-turbo");
    private static final BigDecimal GROQ_MINIMUM_SECONDS = BigDecimal.TEN;

    private final PriceCatalog catalog;

    /**
     * Creates a calculator.
     *
     * @param catalog the prices to use
     */
    public PriceCalculator(PriceCatalog catalog) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
    }

    /**
     * Creates a calculator that uses the price snapshot bundled in this jar.
     *
     * @return a new calculator
     */
    public static PriceCalculator bundled() {
        return new PriceCalculator(PriceCatalog.bundled());
    }

    /**
     * Prices one API call.
     *
     * @param provider the provider id, for example {@code anthropic}; null to infer it from the model
     * @param model the model reference as sent to or returned by the provider
     * @param usage what the call consumed
     * @param at when the call was made, which selects dated and time-of-day prices
     * @return a {@link Price}, or a {@link PriceFailure} if the provider or model is unknown or the usage is invalid
     */
    public PriceResult calculate(String provider, String model, Usage usage, Instant at) {
        return calculate(PriceRequest.builder(model, usage)
                .provider(provider)
                .at(Objects.requireNonNull(at, "at"))
                .build());
    }

    /**
     * Prices one API call.
     *
     * @param request the call
     * @return a {@link Price}, or a {@link PriceFailure} if the provider or model is unknown or the usage is invalid
     */
    public PriceResult calculate(PriceRequest request) {
        String providerId = request.provider;
        String modelRef = CatalogParser.lower(request.model);

        // LiteLLM names the real provider in the model: "anthropic/claude-...".
        boolean litellm = providerId != null && CatalogParser.lower(providerId).equals("litellm");
        int slash = modelRef.indexOf('/');
        if (litellm && slash > 0) {
            String prefix = modelRef.substring(0, slash);
            if (catalog.findProviderById(prefix).isPresent()) {
                providerId = prefix;
                modelRef = modelRef.substring(slash + 1);
                litellm = prefix.equals("litellm");
            }
        }

        Optional<Provider> provider = findProvider(providerId, litellm, request.providerApiUrl, modelRef);
        if (provider.isEmpty()) {
            return new PriceFailure(UNKNOWN_PROVIDER, "No provider matches provider=" + providerId
                    + ", url=" + request.providerApiUrl + ", model=" + modelRef);
        }
        Optional<PriceCatalog.Match> match = findModel(provider.get(), modelRef);
        if (match.isEmpty()) {
            return new PriceFailure(UNKNOWN_MODEL, "No model matches " + modelRef + " in " + provider.get().id());
        }
        try {
            return price(provider.get(), match.get(), request);
        } catch (InvalidUsageException e) {
            return new PriceFailure(INVALID_USAGE, e.getMessage());
        }
    }

    private Optional<Provider> findProvider(String providerId, boolean litellm, String url, String modelRef) {
        if (providerId != null) {
            Optional<Provider> byId = catalog.findProviderById(providerId);
            if (byId.isPresent() || !litellm) {
                return byId;
            }
        }
        if (url != null) {
            return catalog.findProviderByUrl(url);
        }
        return modelRef.isEmpty() ? Optional.empty() : catalog.findProviderByModel(modelRef);
    }

    /** Retries with {@code -20251211} rewritten to {@code -2025-12-11}, a form LiteLLM and OpenRouter emit. */
    private Optional<PriceCatalog.Match> findModel(Provider provider, String modelRef) {
        Optional<PriceCatalog.Match> match = catalog.findModel(provider, modelRef);
        if (match.isPresent()) {
            return match;
        }
        String dashed = COMPACT_DATE.matcher(modelRef).replaceAll(PriceCalculator::dashedDate);
        return dashed.equals(modelRef) ? Optional.empty() : catalog.findModel(provider, dashed);
    }

    private static String dashedDate(MatchResult match) {
        try {
            return "-" + LocalDate.of(
                    Integer.parseInt(match.group(1)),
                    Integer.parseInt(match.group(2)),
                    Integer.parseInt(match.group(3)));
        } catch (DateTimeException e) {
            return match.group();
        }
    }

    private PriceResult price(Provider provider, PriceCatalog.Match match, PriceRequest request)
            throws InvalidUsageException {
        Model model = match.model();
        // Variants belong to the provider that lists them, so a fallback provider's variants are not applied.
        Map<String, String> context = match.owner() == provider ? request.context : Map.of();
        Model.Selected selected = model.select(request.at, context);

        Map<Unit, Rate> rates = new LinkedHashMap<>();
        Set<String> unsupportedRates = new TreeSet<>();
        selected.rates().forEach((priceKey, rate) -> {
            Unit unit = catalog.units.byPriceKey.get(priceKey);
            if (unit == null) {
                unsupportedRates.add(priceKey);
            } else {
                rates.put(unit, rate);
            }
        });
        Optional<String> gap = findCoverageGap(rates.keySet());
        if (gap.isPresent()) {
            return new PriceFailure(INVALID_PRICE_DATA, provider.id() + "/" + model.id() + ": " + gap.get());
        }

        Map<String, BigDecimal> reported = billableQuantities(provider, model, request.usage);
        Map<Unit, BigDecimal> leaves = leafQuantities(rates.keySet(), reported);
        boolean tiered = rates.values().stream().anyMatch(rate -> !rate.tiers().isEmpty());
        BigDecimal totalInput = tiered ? quantityOf(inputTokens(), reported) : BigDecimal.ZERO;

        BigDecimal total = BigDecimal.ZERO;
        BigDecimal input = BigDecimal.ZERO;
        BigDecimal output = BigDecimal.ZERO;
        List<CostComponent> components = new ArrayList<>();
        for (Map.Entry<Unit, Rate> entry : rates.entrySet()) {
            Unit unit = entry.getKey();
            BigDecimal quantity = leaves.get(unit);
            if (quantity.signum() == 0) {
                continue;
            }
            Rate.Tier tier = entry.getValue().tierFor(totalInput);
            BigDecimal rate = tier == null ? entry.getValue().base() : tier.price();
            BigDecimal cost = rate.multiply(quantity, DECIMAL).divide(unit.per(), DECIMAL);
            total = total.add(cost, DECIMAL);
            String direction = unit.dimensions().getOrDefault("direction", "");
            if (direction.equals("input")) {
                input = input.add(cost, DECIMAL);
            } else if (direction.equals("output")) {
                output = output.add(cost, DECIMAL);
            }
            components.add(new CostComponent(unit.usageKey(), quantity, rate, unit.per(),
                    Optional.ofNullable(tier).map(Rate.Tier::start), cost));
        }

        Map<String, BigDecimal> unpriced = new TreeMap<>();
        Map<String, String> foldedInto = new TreeMap<>();
        findUncovered(rates.keySet(), reported, unpriced, foldedInto);
        return new Price(total, input, output, List.copyOf(components),
                Collections.unmodifiableMap(unpriced), Collections.unmodifiableMap(foldedInto),
                Collections.unmodifiableSet(unsupportedRates), provider.id(), model.id(), match.owner().id(),
                selected.variantMatched(), !request.context.isEmpty() && !selected.variantMatched(),
                request.usage.quantities().isEmpty(), catalog.version());
    }

    private Unit inputTokens() throws InvalidUsageException {
        Unit unit = catalog.units.byUsageKey.get("input_tokens");
        if (unit == null) {
            throw new InvalidUsageException("Tiered prices need an input_tokens unit");
        }
        return unit;
    }

    /** Groq bills Whisper for at least ten seconds; genai-prices hard-codes this because the data cannot say it. */
    private static Map<String, BigDecimal> billableQuantities(Provider provider, Model model, Usage usage) {
        Map<String, BigDecimal> reported = usage.quantities();
        if (!provider.id().equals("groq") || !GROQ_WHISPER.contains(model.id())) {
            return reported;
        }
        BigDecimal seconds = reported.getOrDefault("audio_seconds", BigDecimal.ZERO);
        if (seconds.signum() == 0) {
            seconds = reported.getOrDefault("input_audio_seconds", BigDecimal.ZERO);
        }
        if (seconds.signum() == 0) {
            return reported;
        }
        BigDecimal billed = seconds.max(GROQ_MINIMUM_SECONDS);
        Map<String, BigDecimal> adjusted = new HashMap<>(reported);
        adjusted.put("audio_seconds", billed);
        adjusted.put("input_audio_seconds", billed);
        return adjusted;
    }

    /** A priced unit needs its ancestors priced, and two overlapping priced units need their join priced. */
    private Optional<String> findCoverageGap(Set<Unit> priced) {
        for (Unit unit : priced) {
            for (Unit ancestor : catalog.units.byUsageKey.values()) {
                if (ancestor.isAncestorOrSelfOf(unit) && !priced.contains(ancestor)) {
                    return Optional.of(unit.usageKey() + " is priced but " + ancestor.usageKey() + " is not");
                }
            }
            for (Unit other : priced) {
                if (unit.isCompatibleWith(other)) {
                    Unit join = catalog.units.byDimensions.get(unit.joinDimensions(other));
                    if (join == null || !priced.contains(join)) {
                        return Optional.of(unit.usageKey() + " and " + other.usageKey()
                                + " are priced but their overlap is not");
                    }
                }
            }
        }
        return Optional.empty();
    }

    /** Splits overlapping totals so each quantity is billed once, at its most specific priced unit. */
    private Map<Unit, BigDecimal> leafQuantities(Set<Unit> priced, Map<String, BigDecimal> reported)
            throws InvalidUsageException {
        List<Unit> mostSpecificFirst = new ArrayList<>(priced);
        mostSpecificFirst.sort(Comparator.comparing((Unit unit) -> -unit.dimensions().size())
                .thenComparing(Unit::usageKey));
        Map<Unit, BigDecimal> leaves = new HashMap<>();
        for (Unit unit : mostSpecificFirst) {
            if (unit.usageKey().equals(UnitRegistry.REQUESTS)) {
                leaves.put(unit, BigDecimal.ONE);
                continue;
            }
            BigDecimal total = quantityOf(unit, reported);
            BigDecimal parts = BigDecimal.ZERO;
            for (Map.Entry<Unit, BigDecimal> leaf : leaves.entrySet()) {
                if (unit.isAncestorOrSelfOf(leaf.getKey())) {
                    parts = parts.add(leaf.getValue());
                }
            }
            if (parts.compareTo(total) > 0) {
                throw new InvalidUsageException("More specific usage adds up to " + parts.toPlainString()
                        + ", which exceeds " + unit.usageKey() + " (" + total.toPlainString() + ")");
            }
            leaves.put(unit, total.subtract(parts));
        }
        return leaves;
    }

    /** The reported quantity, or zero if absent, unless other reported keys show that it cannot be zero. */
    private BigDecimal quantityOf(Unit unit, Map<String, BigDecimal> reported) throws InvalidUsageException {
        BigDecimal value = reported.get(unit.usageKey());
        if (value != null) {
            return value;
        }
        List<Unit> positive = reported.entrySet().stream()
                .filter(e -> e.getValue().signum() > 0)
                .map(e -> catalog.units.byUsageKey.get(e.getKey()))
                .filter(Objects::nonNull)
                .toList();
        for (Unit part : positive) {
            if (unit.isAncestorOrSelfOf(part)) {
                throw new InvalidUsageException(
                        part.usageKey() + " is reported, so " + unit.usageKey() + " must be reported too");
            }
        }
        for (Unit left : positive) {
            for (Unit right : positive) {
                if (left.isCompatibleWith(right) && !left.isAncestorOrSelfOf(right) && !right.isAncestorOrSelfOf(left)
                        && left.joinDimensions(right).equals(unit.dimensions())) {
                    throw new InvalidUsageException(left.usageKey() + " and " + right.usageKey()
                            + " may overlap, so " + unit.usageKey() + " must be reported too");
                }
            }
        }
        return BigDecimal.ZERO;
    }

    /**
     * Accounts for every reported quantity without a rate of its own: either a broader priced unit includes it, or
     * it is unpriced. If it exceeds the broader unit's reported total, the excess is unpriced.
     */
    private void findUncovered(Set<Unit> priced, Map<String, BigDecimal> reported,
            Map<String, BigDecimal> unpriced, Map<String, String> foldedInto) {
        reported.forEach((usageKey, quantity) -> {
            Unit unit = catalog.units.byUsageKey.get(usageKey);
            if (quantity.signum() == 0 || priced.contains(unit)) {
                return;
            }
            Optional<Unit> broader = unit == null ? Optional.empty() : priced.stream()
                    .filter(candidate -> candidate.isAncestorOrSelfOf(unit))
                    .max(Comparator.comparing(candidate -> candidate.dimensions().size()));
            BigDecimal covered = broader.map(b -> reported.get(b.usageKey())).orElse(BigDecimal.ZERO);
            if (quantity.compareTo(covered) > 0) {
                unpriced.put(usageKey, quantity.subtract(covered));
            }
            if (covered.signum() > 0) {
                foldedInto.put(usageKey, broader.orElseThrow().usageKey());
            }
        });
    }
}
