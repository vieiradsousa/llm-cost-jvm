"""Refresh the vendored price data. This is the only part of the repository that uses the network.

    python3 scripts/refresh_prices.py            # latest commit on main
    python3 scripts/refresh_prices.py <commit>   # a specific commit

It writes prices.json and snapshot.properties, and the upstream schema and licence under data/. Afterwards regenerate
the golden files (see golden/generate_golden.py), run `mvn clean verify`, and review the diff.
"""

import hashlib
import json
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RESOURCES = ROOT / 'llm-cost-core/src/main/resources/llmcost'
REPO = 'pydantic/genai-prices'
FILE = 'prices/new_data/v3/data.json'


def fetch(url):
    request = urllib.request.Request(url, headers={'User-Agent': 'refresh-prices'})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read()


def main():
    ref = sys.argv[1] if len(sys.argv) > 1 else 'main'
    commit = json.loads(fetch(f'https://api.github.com/repos/{REPO}/commits/{ref}'))['sha']
    raw = f'https://raw.githubusercontent.com/{REPO}/{commit}/'
    data = fetch(raw + FILE)
    schema = fetch(raw + 'prices/new_data/v3/data.schema.json')
    licence = fetch(raw + 'LICENSE')

    if not {'units', 'providers'} <= json.loads(data).keys():
        sys.exit('The upstream file no longer has units and providers; nothing was written')
    if licence.decode() not in (ROOT / 'NOTICE').read_text(encoding='utf-8'):
        sys.exit('The upstream licence changed: review it and update NOTICE first; nothing was written')

    (RESOURCES / 'prices.json').write_bytes(data)
    (RESOURCES / 'snapshot.properties').write_text(
        '# Written by scripts/refresh_prices.py. Do not edit by hand.\n'
        f'source=https://github.com/{REPO}\n'
        f'file={FILE}\n'
        f'commit={commit}\n'
        f'retrieved={datetime.now(timezone.utc).date()}\n'
        f'sha256={hashlib.sha256(data).hexdigest()}\n'
    )
    (ROOT / 'data/data.schema.json').write_bytes(schema)
    (ROOT / 'data/genai-prices-LICENSE').write_bytes(licence)
    print(f'Prices are now at {commit}')


if __name__ == '__main__':
    main()
