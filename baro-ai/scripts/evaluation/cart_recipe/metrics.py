"""Recompute the portfolio table from the two immutable local HTTP captures."""
import argparse
import json
import re
from collections import Counter
from decimal import Decimal
from difflib import unified_diff
from math import ceil, isfinite
from statistics import median
import subprocess

from .evidence import ROOT, RUNS, digest, read

REPORT = ROOT / 'docs/reports/cart-recipe-metrics.md'
EVIDENCE = ROOT / 'data/cart-recipe/results/http-metrics.json'
BASE = 'v3live03'
LIVE = 'integrated-live'


def extract(path, expected):
    raw = read(path)
    if digest(raw) != expected:
        raise ValueError(f'{path.name} differs from the recorded run')
    return [dict(caseId=r['caseId'], repeat=r['repeat'], inputHash=digest([r['cart'], r['request']]),
                 success=r['http'] == 200 and r['response']['reason'] == 'OK',
                 cards=bool(r['response']['missingRecommendations']), elapsedMs=r['elapsedMs'],
                 usage=[m.get('costUSD') for m in r['trace']['models'] if m['attempted']])
            for r in raw]


def export(runs=RUNS):
    base, live = runs / BASE, runs / LIVE
    hashes = {s: read(live / (s + '-complete.json')) for s in ('dev', 'final')}
    hashes[BASE] = read(base / 'complete.json')['rows']
    done = read(live / 'complete.json')
    return dict(hashes=hashes, calls=done['calls'], knownUSD=done['knownUSD'],
                baseline=extract(base / 'rows.json', hashes[BASE]),
                dev=extract(live / 'dev.json', hashes['dev']),
                final=extract(live / 'final.json', hashes['final']))


def capture(rows, cases):
    for row in rows:
        if (type(row['repeat']) is not int or not re.fullmatch('[a-f0-9]{64}', row['inputHash'])
                or type(row['success']) is not bool or type(row['cards']) is not bool
                or not isinstance(row['usage'], list)):
            raise ValueError('invalid metric row')
    keys = Counter((r['caseId'], r['repeat']) for r in rows)
    ids = {k[0] for k in keys}
    if len(ids) != cases or keys != Counter((cid, i) for cid in ids for i in (1, 2)):
        raise ValueError('missing, duplicate or unexpected requests')
    indexed = {(r['caseId'], r['repeat']): r for r in rows}
    if any(indexed[cid, 1]['inputHash'] != indexed[cid, 2]['inputHash'] for cid in ids):
        raise ValueError('changed input between repeats')
    return indexed


def matched(before, after):
    if before.keys() != after.keys():
        raise ValueError('different request samples')
    pairs = []
    for key, left in before.items():
        right = after[key]
        if left['inputHash'] != right['inputHash']:
            raise ValueError(f'changed input for {key}')
        if all(r['success'] and r['usage'] and None not in r['usage'] for r in (left, right)):
            pairs.append(key)
    return pairs


def totals(rows):
    calls = [cost for r in rows for cost in r['usage']]
    times = sorted(r['elapsedMs'] for r in rows)
    for value in times + [c for c in calls if c is not None]:
        if type(value) not in (int, float) or not isfinite(value) or value < 0:
            raise ValueError('invalid HTTP duration or cost')
    return dict(n=len(rows), ok=sum(r['success'] for r in rows),
                cards=sum(r['success'] and r['cards'] for r in rows),
                calls=len(calls), unknown=calls.count(None),
                usd=sum((Decimal(str(c)) for c in calls if c is not None), Decimal(0)),
                median=median(times), p95=times[ceil(.95 * len(times)) - 1])


def change(old, new):
    if old == 0:
        raise ValueError('zero denominator for cost comparison')
    rate = (new / old - 1) * 100
    if rate == 0:
        return '변화가 없었다'
    direction = '늘었다' if rate > 0 else '줄었다'
    return f'**{abs(rate):.1f}%** {direction}'


def render(data):
    hashes = data['hashes']
    original = hashes[BASE]
    old = capture(data['baseline'], 60)
    dev = capture(data['dev'], 60)
    final = capture(data['final'], 30)
    if dev.keys() & final.keys():
        raise ValueError('overlapping samples')
    pairs = matched(old, dev)
    if not pairs:
        raise ValueError('no comparable successful requests')
    groups = [totals(list(group.values())) for group in (old, dev, final)]
    prior, current, last = groups
    if (current['calls'] + last['calls'] != data['calls'] or
            round(current['usd'] + last['usd'], 7) != Decimal(str(data['knownUSD']))):
        raise ValueError('integrated call count or cost mismatch')
    a, b = [totals([group[key] for key in pairs]) for group in (old, dev)]
    lines = [
        '# 레시피 추천 성과표',
        '',
        '로컬 API 요청을 문장마다 두 번 실행했다. 시간은 추천 HTTP 요청부터 응답까지 측정했다.',
        '비용은 사용량이 확인된 모델 호출의 추정액이다. 미확인 호출은 금액 합계에서 제외했다.',
        '',
        '| 실행과 표본 | 추천 반환 | 구매 카드 포함 | 중앙값 | P95 | 비용 미확인 호출 | 확인 비용 |',
        '|---|---:|---:|---:|---:|---:|---:|',
    ]
    names = [f'{BASE} 개발 60문장', f'{LIVE} 개발 60문장', f'{LIVE} 최종 30문장']
    for name, g in zip(names, groups, strict=True):
        lines.append(f"| {name} | {g['ok']}/{g['n']} | {g['cards']}/{g['n']} | "
                     f"{g['median']/1000:.2f}초 | {g['p95']/1000:.2f}초 | "
                     f"{g['unknown']}/{g['calls']} | ${g['usd']:.7f} |")
    lines.extend([
        '',
        f"개발 요청 전체 {prior['n']}회 기준으로 확인 비용이 {change(prior['usd'], current['usd'])}.",
        f"두 실행 모두 추천에 성공하고 모든 호출의 비용을 확인한 **{len(pairs)}쌍**에서는 "
        f"${a['usd']:.7f}에서 ${b['usd']:.7f}으로 {change(a['usd'], b['usd'])}.",
        '요청 번호와 반복 회차별로 장바구니와 문장이 일치하는지 확인했다. 성공 쌍의 변화율은 전체에 적용할 수 없다.',
        '',
        '## 원자료 SHA-256',
        '',
        f'- [검산 자료](../../data/cart-recipe/results/http-metrics.json) `{digest(data)}`',
        '',
        f'- {BASE} 개발 `{original}`',
        f"- {LIVE} 개발 `{hashes['dev']}`",
        f"- {LIVE} 최종 `{hashes['final']}`",
        f'- 비교한 요청 번호·회차 목록 `{digest(sorted(pairs))}`',
    ])
    return '\n'.join(lines) + '\n'


def compare(actual, expected):
    if actual != expected:
        diff = unified_diff(actual.splitlines(True), expected.splitlines(True),
                            fromfile='성과표', tofile='실행 기록으로 재계산')
        raise ValueError('성과표와 실행 기록이 다릅니다.\n' + ''.join(diff))


def source(path, staged):
    if staged:
        return subprocess.check_output(['git', 'show', ':baro-ai/' + str(path.relative_to(ROOT))], text=True)
    return path.read_text(encoding='utf-8')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group()
    for option in ('print', 'staged', 'export', 'verify-raw'):
        mode.add_argument('--' + option, action='store_true')
    args = parser.parse_args()
    try:
        data = export() if args.export else json.loads(source(EVIDENCE, args.staged))
        result = render(data)
        if args.export:
            print(json.dumps(data, separators=(',', ':')).replace('},{', '},\n{'))
        elif args.print:
            print(result, end='')
        else:
            if args.verify_raw and digest(export()) != digest(data):
                raise ValueError('raw captures differ from the published evidence')
            compare(source(REPORT, args.staged), result)
            print('성과표와 검산 자료가 일치합니다.')
    except (OSError, ValueError, KeyError) as exc:
        raise SystemExit(str(exc)) from exc
