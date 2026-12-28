# Changelog

## 0.1.0 (unreleased)

- Offline price calculation with the semantics of genai-prices 0.4.1: provider and model matching, dated and
  time-of-day prices, tiers, overlapping token categories, per-request costs and request-specific variants.
- Bundled price snapshot from genai-prices commit `8ab48c28`, and loading of newer files from a path or stream.
- `Usage.Builder.inputTokensExcludingCache` for APIs such as Anthropic's that report cached tokens separately.
- Prices say when they are incomplete: usage without a rate, an ignored request context, or an empty usage.
- `BudgetLimiter`: thread-safe reserve and settle per key. An unknown or incomplete cost, or closing without settling,
  charges the reserved amount; `release()` gives it back.
- `llm-cost-micrometer`: Micrometer counters and OpenTelemetry span attributes.
