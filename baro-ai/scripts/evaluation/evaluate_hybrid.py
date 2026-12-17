"""Compare the two local Search API processes with a kNN-only reference on a frozen catalog."""
import argparse
import csv
import json
import math
import statistics
import time
from collections import Counter
from pathlib import Path
from urllib.parse import urlencode

from cart_recipe.evidence import digest
from cart_recipe.paid import authorize
from verify_snapshot import CATALOG, request, verify

DATA = CATALOG.parents[1] / "search"
QUERIES = ["고등어", "국내산 고등어", "고등오"]


def load_labels():
    labels = {}
    for file in ("mackerel-gold-draft.csv", "mackerel-search-comparison.csv"):
        with (DATA / file).open(encoding="utf-8-sig", newline="") as stream:
            for row in csv.DictReader(stream):
                key = row["검색어"], row["상품ID"]
                if key in labels and labels[key] != row["판정"]:
                    raise ValueError(f"Conflicting judgment for {key}")
                labels[key] = row["판정"]
    return labels


def search(app, query, size):
    params = urlencode({"q": query, "size": size, "page": 0})
    return request(f"{app}/api/v1/search?{params}")["data"]


def vector_search(es, digest, vector):
    filters = [{"terms": {"status": ["ON_SALE", "DISCOUNTED"]}}, {"term": {"sourceHash": digest}}]
    body = {"size": 50, "_source": ["productId", "productName"],
            "knn": {"field": "vector", "query_vector": vector, "k": 50, "num_candidates": 200,
                    "filter": {"bool": {"filter": filters}}}}
    result = request(f"{es}/product/_search?preference=baro-product-search", body)
    if result["timed_out"] or result["_shards"]["failed"]:
        raise ValueError("Incomplete vector search")
    return [r["_source"] for r in result["hits"]["hits"]]


def ids(items):
    return [p["productId"] for p in items]


def fuse(keyword, vector):
    scores = Counter()
    for ranks in [ids(keyword), ids(vector)]:
        for rank, pid in enumerate(ranks, 1):
            scores[pid] += 1 / (60 + rank)
    return sorted(scores, key=lambda pid: (-scores[pid], pid))


def sample(fn):
    start = time.monotonic()
    value = fn()
    return value, round((time.monotonic() - start) * 1000, 2)


def measured(times):
    return {"ms": times, "p50": statistics.median(times), "p95": sorted(times)[math.ceil(len(times) * .95) - 1]}


def counters(app):
    names = request(app + "/actuator/metrics")["names"]
    return {name: request(f"{app}/actuator/metrics/{name}")["measurements"][0]["value"] if name in names else 0
            for name in ("baro.search.embedding.calls", "baro.search.embedding.tokens", "baro.search.hybrid.fallback")}


def run(args):
    if args.out.exists():
        raise FileExistsError(args.out)
    if args.repeats < 1 or not math.isfinite(args.usd_per_million) or args.usd_per_million <= 0:
        raise ValueError("positive repeats and embedding price required")
    if args.keyword.rstrip("/") == args.hybrid.rstrip("/"):
        raise ValueError("use separate keyword and hybrid apps")
    vectors = json.loads(args.query_vectors.read_text())
    count = len(QUERIES) * (1 + 2 * args.repeats)
    scope = "hybrid/" + args.out.name
    inputs = dict(queries=QUERIES, repeats=args.repeats, vectors=digest(vectors),
                  source=args.source_hash, es=args.es, keyword=args.keyword, hybrid=args.hybrid,
                  model="text-embedding-3-small", usdPerMillion=args.usd_per_million,
                  output=str(args.out.resolve()))
    if getattr(args, "plan", False):
        print(json.dumps(dict(scope=scope, inputs=digest(inputs), maxCalls=count)))
        return
    budget = authorize(scope, inputs)
    if budget.limit < count:
        raise ValueError("insufficient approved search calls")
    with args.out.open("x", encoding="utf-8") as out:
        result = evaluate(args, vectors, budget)
        result["knownUSD"] = str(budget.spent)
        print(json.dumps(result, ensure_ascii=False, indent=2), file=out)


def measured_search(app, q, size, budget, price):
    before = counters(app)
    budget.reserve(1)
    try:
        result = sample(lambda: search(app, q, size))
        after = counters(app)
    except Exception:
        budget.record([None])
        raise
    calls = after["baro.search.embedding.calls"] - before["baro.search.embedding.calls"]
    tokens = after["baro.search.embedding.tokens"] - before["baro.search.embedding.tokens"]
    if not ((calls == tokens == 0) or (calls == 1 and tokens > 0 and math.isfinite(tokens))):
        budget.record([None])
        raise ValueError("cannot attribute embedding cost to this request")
    budget.record([tokens * price / 1_000_000])
    return result


def evaluate(args, vectors, budget):
    labels = load_labels()
    snapshot = verify(args.es, CATALOG, args.source_hash)
    keyword_before = counters(args.keyword)
    before = counters(args.hybrid)
    results = {}
    for q in QUERIES:
        keyword = measured_search(args.keyword, q, 50, budget, args.usd_per_million)[0]["content"]
        vector = vector_search(args.es, args.source_hash, vectors[q])
        reference = fuse(keyword, vector)
        times = {key: [] for key in ("keyword", "vectorEsOnly", "hybrid")}
        trials = []
        for _ in range(args.repeats):
            k, kt = measured_search(args.keyword, q, 5, budget, args.usd_per_million)
            v, vt = sample(lambda: vector_search(args.es, args.source_hash, vectors[q]))
            h, ht = measured_search(args.hybrid, q, 5, budget, args.usd_per_million)
            times["keyword"].append(kt)
            times["vectorEsOnly"].append(vt)
            times["hybrid"].append(ht)
            trials.append({"keyword": ids(k["content"]), "vector": ids(v[:5]), "hybrid": ids(h["content"]),
                           "hybridTotal": h["totalElements"], "matchesReference": ids(h["content"]) == reference[:5]})
        results[q] = {"keywordRanks": ids(keyword), "vectorRanks": ids(vector), "expectedRrf": reference,
                      "trials": trials, "latency": {k: measured(v) for k, v in times.items()},
                      "judgments": {pid: labels.get((q, pid), "미평가") for row in trials
                                    for arm in ("keyword", "vector", "hybrid") for pid in row[arm]}}
    after = counters(args.hybrid)
    if counters(args.keyword) != keyword_before:
        raise ValueError("keyword reference used hybrid search")
    if snapshot != verify(args.es, CATALOG, args.source_hash):
        raise ValueError("Catalog revision changed during comparison")
    return {"snapshot": snapshot, "repeats": args.repeats, "queries": results,
            "metricsDelta": {key: after[key] - before[key] for key in before}}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--keyword", required=True)
    parser.add_argument("--hybrid", required=True)
    parser.add_argument("--es", default="http://127.0.0.1:19200")
    parser.add_argument("--source-hash", required=True)
    parser.add_argument("--query-vectors", default=DATA / "mackerel-query-vectors.json", type=Path, help="JSON mapping from query to same-model vector")
    parser.add_argument("--repeats", default=5, type=int)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--plan", action="store_true", help="print approval inputs without network access")
    parser.add_argument("--usd-per-million", type=float, required=True, help="embedding price per million tokens")
    run(parser.parse_args())
