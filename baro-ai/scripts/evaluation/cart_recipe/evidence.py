"""Local evaluation artifacts. No dependency on an application or a live runner."""
from hashlib import sha256
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
RUNS = ROOT / 'build/reports/cart-recipe'
SET = ROOT / 'data/cart-recipe/golden/v3'


def digest(value):
    data = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'))
    return sha256(data.encode()).hexdigest()


def read(path):
    return json.loads(path.read_bytes())


def check_digest(expected, content):
    if sha256(content).hexdigest() != expected:
        raise ValueError('digest mismatch')


def load(name):
    path = SET / (name + '.json')
    raw = path.read_bytes()
    check_digest(read(SET / 'lock.json')['sha256'][path.name], raw)
    return json.loads(raw)


def check_split(dev, final):
    def keys(cases):
        for case in cases:
            yield 'group', case['group']
            yield 'id', case['caseId']
            for product in case['cart']:
                yield 'product', product['productId']
            if case['body'].get('query'):
                yield 'query', ''.join(case['body']['query'].split())

    if not set(keys(dev)).isdisjoint(keys(final)):
        raise ValueError('split leakage')


def write(path, value):
    path.parent.mkdir(exist_ok=True, parents=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
