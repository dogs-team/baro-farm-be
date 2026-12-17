"""Check the local product embedding input names before enabling hybrid search."""
import argparse
import csv
import json
from pathlib import Path
from urllib.request import Request, urlopen

CATALOG = Path(__file__).resolve().parents[2] / "data/recommendations/wholesale-products.csv"
MODEL = "text-embedding-3-small"


def request(url, body=None):
    data = None if body is None else json.dumps(body).encode()
    with urlopen(Request(url, data, {"Content-Type": "application/json"}), timeout=20) as response:
        return json.load(response)


def verify(es, catalog, digest):
    mapping = request(f"{es}/product/_mapping")
    if len(mapping) != 1:
        raise ValueError("Expected exactly one product index")
    physical_index, definition = next(iter(mapping.items()))
    fields = definition["mappings"]
    if fields.get("_meta", {}).get("embedding_model") != MODEL or fields["properties"]["vector"]["dims"] != 768:
        raise ValueError("Unexpected product embedding model or dimensions")
    with catalog.open(encoding="utf-8-sig", newline="") as stream:
        original = {r["상품ID"]: (r["판매상품명"], int(r["원본행"])) for r in csv.DictReader(stream)}
    matched = set()
    query = {"size": 1000, "sort": [{"productId": "asc"}], "_source": ["productId", "productName", "sourceRow"],
             "query": {"bool": {"filter": [{"term": {"sourceHash": digest}}, {"exists": {"field": "vector"}},
                                            {"terms": {"status": ["ON_SALE", "DISCOUNTED"]}}]}}}
    # Run against a stationary local catalog. Recheck the index revision after the scan.
    def revision():
        return request(f"{es}/{physical_index}/_stats?level=shards&filter_path=indices.*.uuid,indices.*.shards.*.routing,indices.*.shards.*.seq_no")["indices"][physical_index]
    before = revision()
    while True:
        response = request(f"{es}/{physical_index}/_search", query)
        if response["timed_out"] or response["_shards"]["failed"]:
            raise ValueError("Incomplete Elasticsearch response")
        hits = response["hits"]["hits"]
        if not hits:
            break
        for hit in hits:
            row = hit["_source"]
            pid = row["productId"]
            if hit["_id"] != pid or original.get(pid) != (row["productName"], row["sourceRow"]) or pid in matched:
                raise ValueError(f"Product embedding input mismatch: {pid}")
            matched.add(pid)
        query["search_after"] = hits[-1]["sort"]
    after = revision()
    def sequence_numbers(stats):
        return sorted((part, copy["seq_no"]["max_seq_no"]) for part, copies in stats["shards"].items()
                      for copy in copies if copy["routing"]["primary"])
    if not matched or before["uuid"] != after["uuid"] or sequence_numbers(before) != sequence_numbers(after):
        raise ValueError("No verified vectors or index changed during verification")
    return {"model": MODEL, "sourceHash": digest, "indexUuid": after["uuid"], "eligible": len(matched),
            "catalogRows": len(original), "primarySequenceNumbers": sequence_numbers(after)}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-hash", required=True)
    parser.add_argument("--es", default="http://127.0.0.1:19200")
    parser.add_argument("--catalog", type=Path, default=CATALOG)
    args = parser.parse_args()
    print(json.dumps(verify(args.es, args.catalog, args.source_hash), ensure_ascii=False))
