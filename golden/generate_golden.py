"""Generate golden files by running the genai-prices Python package on the data vendored in this repository.

    uv run --no-project --python 3.12 --with genai-prices==0.4.1 golden/generate_golden.py

Both sides read the same price file, so any difference is a difference in semantics. The data is installed the way
the package's own updater installs a v3 download (private helpers, hence the pinned package version).
"""

from __future__ import annotations

import json
import random
import warnings
from datetime import UTC, datetime, timedelta
from decimal import Decimal
from pathlib import Path

import genai_prices
from genai_prices import Usage, calc_price, data_snapshot, types
from genai_prices.units import UnitRegistry

ROOT = Path(__file__).resolve().parent.parent
BUNDLED = ROOT / 'llm-cost-core/src/main/resources/llmcost/prices.json'
OUT = ROOT / 'llm-cost-core/src/test/resources/llmcost'
SYNTHETIC = OUT / 'synthetic-prices.json'
NOW = datetime(2026, 12, 25, 12, tzinfo=UTC)
LEAVES = [1009, 20011, 307, 4001, 53, 611, 7001, 83, 907, 101, 11, 1201]

skipped = []  # models that no reference derived from their own rule reaches

assert genai_prices.__version__ == '0.4.1'
warnings.simplefilter('ignore')


def install(path: Path) -> UnitRegistry:
    payload = json.loads(path.read_text())
    registry = UnitRegistry(payload['units'])
    providers = types._providers_from_raw(payload['providers'], registry)
    data_snapshot.set_custom_snapshot(
        data_snapshot.DataSnapshot(providers, from_auto_update=False, _registry=registry)
    )
    return registry


def outcome(function):
    try:
        return function()
    except LookupError as e:
        return 'UNKNOWN_MODEL' if 'find model' in str(e) else 'UNKNOWN_PROVIDER'
    except ValueError as e:
        # The remaining ValueErrors: contradictory usage, or rates that lack an ancestor or join rate.
        bad_rates = ('Missing ancestor price', 'Missing join price', 'Missing registered join')
        return 'INVALID_PRICE_DATA' if str(e).startswith(bad_rates) else 'INVALID_USAGE'


def lookup(ref, provider=None, url=None):
    def run():
        found, model = data_snapshot.get_snapshot().find_provider_model(ref, None, provider, url)
        return [found.id, model.id]

    return [provider, url, ref, outcome(run)]


def price(provider, ref, at, usage, context=None):
    def run():
        result = calc_price(
            Usage(**{k: Decimal(v) for k, v in usage.items()}),
            ref,
            provider_id=provider,
            genai_request_timestamp=at,
            price_context=context or None,
        )
        return [
            result.provider.id,
            result.model.id,
            *(format(p, 'f') for p in (result.input_price, result.output_price, result.total_price)),
        ]

    return [provider, ref, at.isoformat().replace('+00:00', 'Z'), context or {}, usage, outcome(run)]


def literals(rule):
    """Every string in a rule, as a reference that might match it."""
    ((kind, value),) = rule.items()
    if kind in ('or', 'and'):
        return [x for sub in value for x in literals(sub)]
    if kind == 'regex':
        text = value.replace('\\d{8}', '20261011').replace('\\d{4}-\\d{2}-\\d{2}', '2026-10-11').replace('\\d', '1')
        return [text.replace('\\', '').strip('^$')]
    return [value, value + '-x', 'x-' + value] if kind != 'equals' else [value]


def rate_sets(model):
    prices = model['prices']
    yield from ([p['prices'] for p in prices] if isinstance(prices, list) else [prices])
    yield from (v['prices'] for v in model.get('price_variants') or [])


def usage_for(model, registry, scale=1):
    """A coherent usage covering every unit the model prices, with a distinct amount in each leaf."""
    keys = sorted({k for rates in rate_sets(model) for k, v in rates.items() if v is not None})
    units = [registry._units_by_price_key[k] for k in keys if k in registry._units_by_price_key]
    units = [u for u in units if u.usage_key != 'requests']
    leaf = {u.usage_key: LEAVES[i % len(LEAVES)] * scale for i, u in enumerate(units)}
    return {
        u.usage_key: str(sum(leaf[d.usage_key] for d in units if u.dimensions.items() <= d.dimensions.items()))
        for u in units
    }


def instants(model):
    entries = (model['prices'] if isinstance(model['prices'], list) else []) + (model.get('price_variants') or [])
    result = {NOW}
    for constraint in (e.get('constraint') or {} for e in entries):
        if 'start_date' in constraint:
            start = datetime.fromisoformat(constraint['start_date']).replace(tzinfo=UTC)
            result |= {start, start - timedelta(seconds=1)}
        for key in ('start_time', 'end_time'):
            if key in constraint:
                time = datetime.fromisoformat('2026-12-25T' + constraint[key])
                time = time.replace(tzinfo=UTC) if time.tzinfo is None else time.astimezone(UTC)
                result |= {time, time - timedelta(seconds=1)}
    return sorted(result)


def tier_starts(model):
    return sorted(
        {t['start'] for rates in rate_sets(model) for v in rates.values() if isinstance(v, dict) for t in v['tiers']}
    )


def model_cases(provider, model, registry):
    ref = next(
        (r for r in literals(model['match']) if lookup(r, provider)[3] == [provider, model['id']]), None
    )
    if ref is None:
        skipped.append(f"{provider}/{model['id']}")
        return
    usage = usage_for(model, registry)
    contexts = [{}]
    for variant in model.get('price_variants') or []:
        if variant['when'] not in contexts:
            contexts.append(variant['when'])
    for at in instants(model):
        for context in contexts:
            yield price(provider, ref, at, usage, context)
    for start in tier_starts(model):
        for total in (start, start + 1):
            yield price(provider, ref, NOW, {**usage, 'input_tokens': str(total)})


def fuzz_cases(refs, registry, count):
    """Random usage: overlaps, omissions and contradictions."""
    rng = random.Random(20261226)
    keys = [k for k in registry.units if k != 'requests']
    common = [k for k in keys if k in ('input_tokens', 'output_tokens', 'cache_read_tokens', 'cache_write_tokens')]
    for _ in range(count):
        provider, ref = rng.choice(refs)
        chosen = {k for k in common if rng.random() < 0.8} | set(rng.sample(keys, rng.choice([0, 0, 1, 2])))
        usage = {}
        for key in sorted(chosen):
            big = key in ('input_tokens', 'output_tokens')
            value = Decimal(rng.randrange(0, 600_000 if big else 60_000))
            if rng.random() < 0.05:
                value += Decimal(rng.randrange(1, 1000)) / 1000
            usage[key] = str(value)
        at = datetime(2025, 1, 1, tzinfo=UTC) + timedelta(seconds=rng.randrange(0, 2 * 365 * 86400))
        yield price(provider, ref, at, usage)


def write(name, rows):
    rows = list(rows)
    with (OUT / name).open('w', encoding='utf-8', newline='\n') as f:
        f.writelines(json.dumps(row, separators=(',', ':'), ensure_ascii=False) + '\n' for row in rows)
    print(name, len(rows))


def bundled():
    registry = install(BUNDLED)
    providers = json.loads(BUNDLED.read_text())['providers']
    lookups, prices, refs = [], [], []
    for provider in providers:
        pid = provider['id']
        for spelling in (pid, f' {pid.upper()} ', pid + '-x', 'x' + pid):
            lookups.append(lookup('gpt-4o', spelling))
        host = provider['api_pattern'].replace('\\', '').split('(')[0]
        for url in (host, host + '/v1/chat', 'https://proxy.example/?u=' + host):
            lookups.append(lookup('gpt-4o', None, url))
        for model in provider['models']:
            candidates = literals(model['match'])
            lookups += [lookup(ref, pid) for ref in candidates]
            first = candidates[0]
            lookups.append(lookup(first))
            lookups.append(lookup(first.upper() + '-20251211', pid))
            if '-20' in first:
                lookups.append(lookup(first.replace('-', ''), pid))
                lookups.append(lookup(f'{pid}/{first}', 'litellm'))
            refs.append((pid, first))
            prices += model_cases(pid, model, registry)
    for pid in ('azure', 'google'):
        for ref in ('claude-opus-4-5', 'gpt-4o', 'grok-4.3', 'deepseek-chat', 'gemini-2.5-pro', 'nope'):
            lookups.append(lookup(ref, pid))
    for ref in ('', '/', 'nope', 'openai/gpt-4o', 'nope/gpt-4o', 'gpt-4o', 'litellm/gpt-4o', '/gpt-4o'):
        for pid in ('litellm', 'LiteLLM', None, 'nope', ''):
            lookups.append(lookup(ref, pid))
            lookups.append(lookup(ref, pid, 'https://api.openai.com/v1'))
    for model in ('whisper-large-v3', 'whisper-large-v3-turbo'):
        for usage in (
            {'audio_seconds': '3'}, {'input_audio_seconds': '3.5'}, {'audio_seconds': '0', 'input_audio_seconds': '4'},
            {'audio_seconds': '0'}, {'audio_seconds': '10.25'}, {'input_audio_seconds': '3600'}, {},
        ):
            prices.append(price('groq', model, NOW, usage))
    for context in ({'service_tier': 'flex'}, {'service_tier': 'FLEX'}, {'processing': 'batch', 'other': 'x'}):
        for pid in ('openai', 'azure'):
            prices.append(price(pid, 'o3', NOW, {'input_tokens': '1000', 'output_tokens': '1000'}, context))
    prices += fuzz_cases(refs, registry, 4000)
    write('golden-lookups.jsonl', lookups)
    write('golden-prices.jsonl', prices)


def synthetic():
    registry = install(SYNTHETIC)
    providers = json.loads(SYNTHETIC.read_text())['providers']
    rows, refs = [], []
    for provider in providers:
        for model in provider['models']:
            ref = literals(model['match'])[0]
            refs.append((provider['id'], ref))
            rows += model_cases(provider['id'], model, registry)
    tokens = {'input_tokens': '1000', 'output_tokens': '500'}
    for ref in ('alpha-no-ancestor', 'alpha-no-join', 'alpha-unknown-rate', 'alpha-free', 'my-audio-x',
                'alpha-dated-20251211', 'alpha-dated-20251311', 'alpha-clock-20251211', 'missing'):
        for pid in ('alpha', 'beta', 'gamma', 'gamma-cloud', 'my-ALPHA', None):
            rows.append(price(pid, ref, NOW, tokens))
    for usage in (
        {'cache_read_tokens': '5'}, {'input_tokens': '4', 'cache_read_tokens': '5'},
        {'input_tokens': '100', 'cache_read_tokens': '60', 'input_audio_tokens': '60'},
        {'input_tokens': '100', 'cache_read_tokens': '60', 'input_audio_tokens': '60', 'cache_audio_read_tokens': '20'},
        {'input_tokens': '100', 'cache_read_tokens': '60', 'input_audio_tokens': '60', 'cache_audio_read_tokens': '10'},
        {'input_audio_seconds': '0.333'}, {'web_searches': '7'}, {'hologram_tokens': '7'}, {},
    ):
        rows.append(price('alpha', 'my-audio-x', NOW, usage))
        rows.append(price('alpha', 'alpha-tiers', NOW, usage))
    for month in (4, 6):
        for context in ({'tier': 'flex'}, {'tier': 'flex', 'region': 'eu'}, {'region': 'eu'}, {'tier': 'Flex'}):
            for pid in ('alpha', 'beta'):
                rows.append(price(pid, 'alpha-variant', datetime(2026, month, 1, tzinfo=UTC), tokens, context))
    refs += [('alpha', 'my-audio-x')] * 4
    rows += fuzz_cases(refs, registry, 1000)
    write('golden-synthetic.jsonl', rows)


if __name__ == '__main__':
    bundled()
    synthetic()
    print('models without a price case:', len(skipped), skipped)
