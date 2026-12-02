"""Read the local product index and replay the two product-detail rankings in one snapshot."""
import csv
import hashlib
import json
import sys
from collections import defaultdict
from pathlib import Path
from urllib.request import Request, urlopen

ES = "http://127.0.0.1:19200"
SEED = "barofarm-category-filter-20261206"
ELIGIBLE = [{"terms": {"status": ["ON_SALE", "DISCOUNTED"]}}, {"exists": {"field": "vector"}}]
FOCUS = ["햇감자 2kg 대 (70-100g)", "깐양파 10kg", "옥수수/단옥수수", "고구마/밤고구마",
         "수제꿀맛 고구마말랭이3종 45g 특화상품 5입", "<12월 31일 도착>HACCP 해남참 절임배추20kg",
         "(11/17)청도홍시5kg박스(30-36입)", "곶감/곶감(일반)"]


def order(key, value):
    return hashlib.sha256(f"{SEED}/{key}/{value}".encode()).digest()


def request(method, path, body=None):
    data = None if body is None else json.dumps(body).encode()
    req = Request(ES + path, data=data, method=method, headers={"Content-Type": "application/json"})
    with urlopen(req, timeout=90) as resp:
        return json.load(resp)


def choose(docs):
    cohorts = defaultdict(list)
    groups = defaultdict(list)
    names = defaultdict(list)
    for pid, doc in docs.items():
        groups[doc["productCategoryCode"]].append(pid)
        names[doc["productName"]].append(pid)
    for pid in sorted(docs, key=lambda p: order("simple", p))[:60]:
        cohorts[pid].append("uniform")
    for group in groups.values():
        cohorts[min(group, key=lambda p: order("shelves", p))].append("shelves")
    for name in FOCUS:
        ids = names[name]
        if len(ids) != 1:
            raise ValueError(f"Expected one eligible listing for {name}, got {len(ids)}")
        cohorts[ids[0]].append("focus")
    return cohorts


def measure(output):
    meta = request("GET", "/product/_settings?filter_path=*.settings.index.uuid")
    pit = request("POST", "/product/_pit?keep_alive=5m")["id"]

    def search(**body):
        nonlocal pit
        reply = request("POST", "/_search", dict(body, pit={"id": pit, "keep_alive": "5m"}))
        if reply["timed_out"] or reply["_shards"]["failed"]:
            raise RuntimeError("Incomplete Elasticsearch response")
        pit = reply.get("pit_id", pit)
        return reply["hits"]["hits"]

    try:
        docs = {}
        after = {}
        while True:
            hits = search(size=1000, sort=["_shard_doc"], query={"bool": {"filter": ELIGIBLE}},
                          _source=["productName", "productCategoryCode", "productCategoryName"], **after)
            if not hits:
                break
            docs.update((h["_id"], h["_source"]) for h in hits)
            after = {"search_after": hits[-1]["sort"]}
        cohorts = choose(docs)
        vectors = search(size=len(cohorts), query={"ids": {"values": list(cohorts)}}, _source=["vector"])
        if len(vectors) != len(cohorts):
            raise ValueError("Missing reference vectors")
        rows = []
        for hit in vectors:
            pid = hit["_id"]
            vec = hit["_source"]["vector"]
            assert len(vec) == 768
            q = docs[pid]
            for arm in ("baseline", "same_leaf"):
                filters = ELIGIBLE.copy()
                if arm == "same_leaf":
                    filters.append({"term": {"productCategoryCode": q["productCategoryCode"]}})
                scoring = {"query": {"bool": {"filter": filters, "must_not": [{"ids": {"values": [pid]}}]}},
                           "script": {"source": "cosineSimilarity(params.query_vector, 'vector') + 1.0",
                                      "params": {"query_vector": vec}}}
                matches = search(size=3, query={"script_score": scoring}, _source=False)
                # Store even empty arms, so short and empty lists enter the denominator.
                for rank, match in enumerate(matches or [None], 1):
                    cid = match["_id"] if match else ""
                    candidate = docs.get(cid, {})
                    rows.append([pid, q["productName"], q["productCategoryCode"], q["productCategoryName"],
                                 "+".join(cohorts[pid]), arm, rank if match else "", cid,
                                 candidate.get("productName", ""), candidate.get("productCategoryName", ""),
                                 match["_score"] if match else ""])
        fields = ["source_id", "source_name", "source_code", "source_leaf", "sample", "arm", "rank",
                  "candidate_id", "candidate_name", "candidate_leaf", "score"]
        with output.open("w", encoding="utf-8", newline="") as out:
            writer = csv.writer(out)
            writer.writerow(fields)
            writer.writerows(rows)
        print(json.dumps({"index": meta, "eligible": len(docs), "sources": len(cohorts),
                          "leaf_codes": len({d["productCategoryCode"] for d in docs.values()})}))
    finally:
        request("DELETE", "/_pit", {"id": pit})


if __name__ == "__main__":
    measure(Path(sys.argv[1]))
