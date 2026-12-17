"""저장된 로컬 HTTP 응답을 기준으로 레시피 추천 성과표를 검산한다."""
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
    return [metric_row(r) for r in raw]


def metric_row(row):
    return dict(caseId=row['caseId'], repeat=row['repeat'],
                inputHash=digest([row['cart'], row['request']]),
                success=row['http'] == 200 and row['response']['reason'] == 'OK',
                cards=bool(row['response']['missingRecommendations']), elapsedMs=row['elapsedMs'],
                usage=[m.get('costUSD') for m in row['trace']['models'] if m['attempted']])


def export(runs=RUNS):
    base, live = runs / BASE, runs / LIVE
    hashes = {s: read(live / (s + '-complete.json')) for s in ('dev', 'final')}
    hashes[BASE] = read(base / 'complete.json')['rows']
    done = read(live / 'complete.json')
    return dict(hashes=hashes, calls=done['calls'], knownUSD=done['knownUSD'],
                baseline=extract(base / 'rows.json', hashes[BASE]),
                dev=extract(live / 'dev.json', hashes['dev']),
                final=extract(live / 'final.json', hashes['final']))


def index_rows(rows):
    indexed = {}
    for row in rows:
        if (type(row['repeat']) is not int or not re.fullmatch('[a-f0-9]{64}', row['inputHash'])
                or type(row['success']) is not bool or type(row['cards']) is not bool
                or not isinstance(row['usage'], list)):
            raise ValueError('invalid metric row')
        key = row['caseId'], row['repeat']
        if key in indexed:
            raise ValueError('duplicate request')
        indexed[key] = row
    return indexed


def capture(rows, cases):
    indexed = index_rows(rows)
    keys = Counter(indexed.keys())
    ids = {k[0] for k in keys}
    if len(ids) != cases or keys != Counter((cid, i) for cid in ids for i in (1, 2)):
        raise ValueError('missing, duplicate or unexpected requests')
    if any(indexed[cid, 1]['inputHash'] != indexed[cid, 2]['inputHash'] for cid in ids):
        raise ValueError('changed input between repeats')
    return indexed


def _successful_with_known_cost(row):
    # 호출 내역이 없으면 비용이 0달러였다고 볼 수 없다.
    return row['success'] and bool(row['usage']) and None not in row['usage']


def matched(before, after):
    """입력이 같은지 검사하고, 양쪽 모두 추천에 성공해 비용을 확인한 요청 쌍을 반환한다."""
    if before.keys() != after.keys():
        raise ValueError('different request samples')
    pairs = []
    for key, baseline in before.items():
        current = after[key]
        if baseline['inputHash'] != current['inputHash']:
            raise ValueError(f'changed input for {key}')
        if _successful_with_known_cost(baseline) and _successful_with_known_cost(current):
            pairs.append(key)
    return pairs


def totals(rows):
    """추천 실패도 요청 수와 응답 시간에 포함하고, 비용이 누락된 호출도 호출 수에 포함한다."""
    calls = [cost for row in rows for cost in row['usage']]
    known_costs = [cost for cost in calls if cost is not None]
    times = sorted(row['elapsedMs'] for row in rows)
    for value in times + known_costs:
        if type(value) not in (int, float) or not isfinite(value) or value < 0:
            raise ValueError('invalid HTTP duration or cost')

    # P95는 응답 시간 순으로 전체의 95%를 처음 채우는 요청의 시간이다.
    p95_rank = ceil(.95 * len(times))
    return dict(
        n=len(rows),
        ok=sum(row['success'] for row in rows),
        cards=sum(row['success'] and row['cards'] for row in rows),
        calls=len(calls),
        unknown=calls.count(None),
        usd=sum((Decimal(str(cost)) for cost in known_costs), Decimal(0)),
        median=median(times),
        p95=times[p95_rank - 1],
    )


def change(old, new):
    if old == 0:
        raise ValueError('zero denominator for cost comparison')
    rate = (new / old - 1) * 100
    if rate == 0:
        return '변화가 없었다'
    direction = '늘었다' if rate > 0 else '줄었다'
    return f'**{abs(rate):.1f}%** {direction}'


def _summarize(data):
    """전체 요청과 비용 비교가 가능한 요청 쌍을 각각 집계한다."""
    baseline = capture(data['baseline'], 60)
    dev = capture(data['dev'], 60)
    final = capture(data['final'], 30)
    if dev.keys() & final.keys():
        raise ValueError('overlapping samples')
    pairs = matched(baseline, dev)
    if not pairs:
        raise ValueError('no comparable successful requests')

    baseline_totals = totals(list(baseline.values()))
    dev_totals = totals(list(dev.values()))
    final_totals = totals(list(final.values()))

    # 통합 실행의 호출 수와 비용에는 기준 실행이 포함되지 않는다.
    integrated_calls = dev_totals['calls'] + final_totals['calls']
    integrated_usd = round(dev_totals['usd'] + final_totals['usd'], 7)
    if integrated_calls != data['calls'] or integrated_usd != Decimal(str(data['knownUSD'])):
        raise ValueError('integrated call count or cost mismatch')

    return dict(
        baseline=baseline_totals,
        dev=dev_totals,
        final=final_totals,
        pairs=pairs,
        paired_baseline_usd=totals([baseline[key] for key in pairs])['usd'],
        paired_dev_usd=totals([dev[key] for key in pairs])['usd'],
    )


def _format_row(name, group):
    return (f"| {name} | {group['ok']}/{group['n']} | {group['cards']}/{group['n']} | "
            f"{group['median']/1000:.2f}초 | {group['p95']/1000:.2f}초 | "
            f"{group['unknown']}/{group['calls']} | ${group['usd']:.7f} |")


def render(data):
    """요청 기록을 검산하고 마크다운 성과표를 만든다."""
    hashes = data['hashes']
    baseline_hash = hashes[BASE]
    summary = _summarize(data)
    baseline = summary['baseline']
    dev = summary['dev']
    pairs = summary['pairs']
    paired_baseline_usd = summary['paired_baseline_usd']
    paired_dev_usd = summary['paired_dev_usd']
    overall_change = change(baseline['usd'], dev['usd'])
    paired_change = change(paired_baseline_usd, paired_dev_usd)
    lines = [
        '# 레시피 추천 성과표',
        '',
        '로컬 API 요청을 문장마다 두 번 실행했다. 시간은 추천 HTTP 요청부터 응답까지 측정했다.',
        '비용은 사용량이 확인된 모델 호출의 추정액이다. 미확인 호출은 금액 합계에서 제외했다.',
        '',
        '| 실행과 표본 | 추천 반환 | 구매 카드 포함 | 중앙값 | P95 | 비용 미확인 호출 | 확인 비용 |',
        '|---|---:|---:|---:|---:|---:|---:|',
        _format_row(f'{BASE} 개발 60문장', baseline),
        _format_row(f'{LIVE} 개발 60문장', dev),
        _format_row(f'{LIVE} 최종 30문장', summary['final']),
        '',
        f"개발 요청 전체 {baseline['n']}회 기준으로 확인 비용이 {overall_change}.",
        f"두 실행 모두 추천에 성공하고 모든 호출의 비용을 확인한 **{len(pairs)}쌍**에서는 "
        f"${paired_baseline_usd:.7f}에서 ${paired_dev_usd:.7f}으로 {paired_change}.",
        '요청 번호와 반복 회차별로 장바구니와 문장이 일치하는지 확인했다. 성공 쌍의 변화율은 전체에 적용할 수 없다.',
        '',
        '## 원자료 SHA-256',
        '',
        f'- [검산 자료](../../data/cart-recipe/results/http-metrics.json) `{digest(data)}`',
        '',
        f'- {BASE} 개발 `{baseline_hash}`',
        f"- {LIVE} 개발 `{hashes['dev']}`",
        f"- {LIVE} 최종 `{hashes['final']}`",
        f'- 비교한 요청 번호·회차 목록 `{digest(sorted(pairs))}`',
    ]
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
