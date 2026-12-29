# llm-cost-jvm

Prices LLM API calls inside your JVM. Give it a provider, a model, token counts and a time; it returns the estimated
cost in USD with a breakdown. Nothing leaves the process: the prices are a file in the jar, and the library contains
no networking code.

The price data and pricing rules come from [pydantic/genai-prices](https://github.com/pydantic/genai-prices) (MIT).
This project is **not affiliated with or endorsed by Pydantic**.

**Which one should you use?** Pydantic has an open pull request for an official Java client
([genai-prices#852](https://github.com/pydantic/genai-prices/pull/852)). As proposed, it calls their HTTP API, so
prices and pricing logic are always theirs and current, and it can also price a raw provider response. Choose this
library if you do not want a network call, or do not want usage data to leave your process, and accept that you must
update the prices yourself.

## Install

From Maven Central. It needs Java 17 or newer; the tests pass on Java 17 and 21.

```xml
<dependency>
  <groupId>io.github.vieiradsousa</groupId>
  <artifactId>llm-cost-core</artifactId> <!-- or llm-cost-micrometer -->
  <version>0.1.0</version>
</dependency>
```

To build from source, run `mvn clean verify` with JDK 21.

| Module | Contents | Dependencies |
| --- | --- | --- |
| `llm-cost-core` | calculator, price data, budget limiter | none |
| `llm-cost-micrometer` | Micrometer counters, OpenTelemetry span attributes | core; both APIs are optional |

## Before you start: Anthropic token counts

Anthropic's `input_tokens` leaves out cached tokens; OpenAI's includes them. Passing Anthropic's number to
`inputTokens(...)` gives a price that is **too low and looks complete**. The library cannot detect this. Use:

```java
Usage.builder()
        .inputTokensExcludingCache(input_tokens, cache_read_input_tokens, cache_creation_input_tokens)
        .cacheWrite1hTokens(ephemeral_1h_input_tokens)   // from cache_creation; omit if you only use 5-minute caching
        .outputTokens(output_tokens)
```

## Quick start

Save as `QuickStart.java` in this folder:

```java
import java.math.BigDecimal;
import java.time.Instant;
import llmcost.*;

public class QuickStart {
    public static void main(String[] args) {
        PriceCalculator calculator = PriceCalculator.bundled();
        Usage usage = Usage.builder()
                .inputTokensExcludingCache(4_000, 6_000, 0)   // Anthropic: uncached, cache reads, cache writes
                .outputTokens(500)
                .build();

        PriceResult result = calculator.calculate(
                "anthropic", "claude-sonnet-4-5", usage, Instant.parse("2026-12-01T00:00:00Z"));

        if (result instanceof Price price) {
            System.out.println(price.totalCost().toPlainString() + " USD, complete: " + price.isComplete());
            price.components().forEach(c -> System.out.println(
                    "  " + c.quantity() + " " + c.usageKey() + " = " + c.cost().toPlainString()));
        } else if (result instanceof PriceFailure failure) {
            System.out.println(failure.reason() + ": " + failure.message());
        }

        // Reserve the worst case before a call, settle the real cost after it.
        BudgetLimiter<String> budget = new BudgetLimiter<>(team -> new BigDecimal("50"));
        try (var reservation = budget.tryReserve("search-team", new BigDecimal("0.10")).orElseThrow()) {
            // ... call the model and price its usage here ...
            reservation.settle(result);   // charges the full 0.10 if the cost is unknown or incomplete
        }
        System.out.println("left: " + budget.status("search-team").remaining().toPlainString());
    }
}
```

```sh
java -cp llm-cost-core/target/llm-cost-core-0.1.0.jar QuickStart.java
```

```text
0.0213 USD, complete: true
  4000 input_tokens = 0.012
  6000 cache_read_tokens = 0.0018
  500 output_tokens = 0.0075
left: 49.9787
```

## Reading the result

`calculate` returns a `Price` or a `PriceFailure`. An unknown provider or model, or usage that contradicts itself, is
a failure with a reason, never a zero price.

A `Price` can still be partial, so check `isComplete()`:

- `unpriced()` lists quantities that no rate covers. They are not in the total. A model that upstream lists without any
  rates gives a total of zero with all its usage listed here.
- `foldedInto()` lists quantities that a broader rate covered, such as reasoning tokens billed as output tokens. If the
  provider really has a separate rate that upstream does not list, the total is off.
- `unsupportedRates()` lists rates of the model whose unit the price data does not define.
- `contextIgnored()` is true if you asked for a rate such as batch and none matched. The total is then the standard price,
  as upstream returns it; the real cost may be lower (batch) or higher (priority).
- `usageEmpty()` is true if the usage had no entries at all, which usually means it was lost on the way.

`foldedInto()` alone does not make a price incomplete. The other four do.

`snapshotVersion()` names the price data, for your audit trail.

## Counting tokens correctly

**Totals include their parts.** `inputTokens` is all input: uncached, cache reads, cache writes and audio.
`outputTokens` includes reasoning. OpenAI reports it that way. Anthropic does not include cached tokens, see
[above](#before-you-start-anthropic-token-counts). If you use Anthropic's compaction, its top-level counts also leave out
the compaction step: add up the entries of `usage.iterations`.

Omitting a total while reporting a part is an `INVALID_USAGE` failure. So is a part larger than its total, and an
ambiguous overlap: if you report cached and audio tokens for a model that prices cached audio separately, you must also
report `cacheAudioReadTokens`, even if it is zero.

`quantity(key, amount)` sets any other genai-prices unit, for example `input_image_tokens`.

## Pricing rules

These follow the upstream Python code:

- **Tiers are cliffs, not brackets.** Once total input tokens *exceed* a tier's start, that tier's rate applies to every
  token in the request, output included.
- **Dates and times are UTC.** A dated price starts at midnight UTC. When several prices are active, the last listed wins.
- **Matching** ignores case. The first matching model in the provider's list wins, then one step of fallback providers
  (Azure falls back to OpenAI, for example; see `rateProviderId()`). Pass a null provider to infer it from the model.
- **Batch, flex and priority rates** apply only if you ask for them:

  ```java
  PriceRequest.builder("o3", usage).provider("openai").context("processing", "batch").build()
  ```

  If nothing matches the context you get the standard price, marked incomplete with `contextIgnored()`. Pass only
  properties that select a different rate: `service_tier=default`, for example, is unknown for most models.
- **Groq Whisper** is billed for at least 10 seconds of audio.
- Arithmetic uses 28 significant digits with half-even rounding, like Python's default decimal context.

## Budgets

`BudgetLimiter` works with any key type: a team name, or a record of tenant and feature. Competing threads cannot
reserve more than the limit. The limit can only be exceeded if a call costs more than was reserved for it, so reserve an
upper bound: price the request with its maximum output tokens.

Uncertainty is charged, not forgiven:

- `settle(PriceResult)` charges the cost only if the price is complete. Otherwise it charges the reserved amount, or the
  partial total if that is higher.
- Closing without settling, for example because an exception was thrown, charges the reserved amount.
- `release()` gives the amount back. Call it only when you know the call was not billed, such as a refused connection.

Always use try-with-resources. A reservation that is never settled, released or closed holds its amount for the life of
the limiter, and `reset` does not recover it. Keys with settled costs stay in memory until `reset`, so do not use unbounded
keys such as request ids. Amounts and limits must be from 0 to 10^18 with at most 100 decimal places.

Budgets live in one process's memory. They are not shared between instances and do not survive a restart. There are no
time windows: call `reset(key)` when a new period starts.

## Metrics and traces

```java
new LlmCostMetrics(meterRegistry).record(result);   // llmcost.micrometer
LlmCostAttributes.record(span, result);             // llmcost.otel
```

Create one `LlmCostMetrics` and reuse it. It counts `llm.cost.usd` by provider, model and component, and
`llm.cost.calculations` by provider, model and outcome.

**Cardinality.** Tag values come from the price data, never from the model name a caller sent, and after 100 distinct
models further ones are counted as `other` (the cap is a constructor argument). Do not add tenant or user tags; put
those on spans or in logs. Counters are `double`, so do not invoice from them.

**Span attributes.** The [OpenTelemetry GenAI conventions](https://github.com/open-telemetry/semantic-conventions-genai)
define token usage attributes but no cost attribute (checked at commit `56cac97`, 2026-12-24). Cost is therefore
recorded under this library's own names, which are not a standard: `llmcost.total_usd`, `llmcost.input_usd`,
`llmcost.output_usd`, `llmcost.outcome`, `llmcost.unpriced` and `llmcost.snapshot_version`. It writes no `gen_ai.*`
attributes; your GenAI instrumentation owns those.

## Price data

The jar contains `prices/new_data/v3/data.json` from genai-prices commit
`8ab48c28698bb6335d50b02bd9766f2149d1d9cc`, retrieved 2026-12-25. Upstream's better-known `prices/data.json` and
`data_slim.json` are frozen and no longer receive price updates, so they are not used, but they can still be loaded.

**Prices go stale.** To use newer data without a new jar, download the file yourself and load it:

```java
PriceCalculator calculator = new PriceCalculator(PriceCatalog.load(Path.of("/etc/llm/prices.json")));
```

Calculators are immutable; to reload, build a new one and swap the reference. Only load files you trust: they contain
regular expressions that run on every lookup.

To refresh the bundled snapshot (these commands use the network):

```sh
python3 scripts/refresh_prices.py
uv run --no-project --python 3.12 --with genai-prices==0.4.1 golden/generate_golden.py
mvn clean verify
```

Some unit tests assert specific prices and may need updating if upstream corrects them.

## How it is tested

`golden/generate_golden.py` runs the upstream Python package, version 0.4.1, on the same price file that is in the jar
and records the results. The Java tests compare every row:

- 11,007 provider and model lookups
- 9,147 prices: every model of all 47 providers, on both sides of every price change, daily window edge and tier
  threshold, for each request variant, plus 4,000 random usages
- 1,128 prices on a synthetic file, for cases the real data lacks: several tiers, windows that cross midnight, time
  offsets and inconsistent rates

There are no known differences in these results. The failure *categories* are compared, not the message texts.

## Limitations

- Results are estimates. They exclude taxes, credits, negotiated discounts and anything upstream does not model, and are
  only as correct as the upstream data.
- It does not read provider responses. You supply the token counts. (genai-prices can extract them; this library does not.)
- Upstream's Python package warns when it ignores a unit; this library reports it in the result instead.
- Price files are parsed more strictly than upstream: duplicate keys, negative prices and unknown rule types are rejected
  when loading.
- If several parts are each within a total that has the only rate, but together exceed it, the total is billed and the
  price counts as complete. For example, 80 cache reads and 80 cache writes in 100 input tokens, for a model with only an
  input rate. Upstream does the same. The only trace is that `foldedInto()` maps both to `input_tokens`.
- Quantities are limited to 10^18.

## License

Apache-2.0, see [LICENSE](LICENSE). The bundled price data is MIT-licensed, see [NOTICE](NOTICE).
