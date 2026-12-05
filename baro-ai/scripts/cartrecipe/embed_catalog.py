"""Backfill the source catalog's real 768-dimensional vectors, resuming from local MySQL.

python3 embed_catalog.py PATH_TO_WHOLESALE_CSV --mysql-env PATH_TO_LOCAL_MYSQL_ENV
Only original public product names are sent to the configured OpenAI embedding model.
Quotas stop the pass. Repeat the command to resume with persisted vectors.
"""
import argparse
from collections import defaultdict
import hashlib
import json
import math
import os
from pathlib import Path
import subprocess
import urllib.error
import urllib.request
from uuid import NAMESPACE_URL, uuid5

from import_source import CATALOG, MYSQL, local_es, catalog_source_rows, sql_text
from prepare_catalog import mysql

# application.yml의 상품 임베딩 모델과 기존 벡터 공간을 맞춘다.
MODEL = "text-embedding-3-small"
# product 인덱스와 상세·개인화 검색이 함께 사용하는 출력 차원이다.
DIMS = 768


# 임베딩 캐시용 로컬 MySQL에서 SQL을 실행하고 표준 출력의 행을 반환한다.
def cache_sql(statement):
    return subprocess.run(MYSQL, input=statement, text=True, capture_output=True, check=True).stdout


# 판매명 원문을 UTF-8로 해시해 임베딩 캐시의 상품명 키를 만든다.
def sha(name):
    return hashlib.sha256(name.encode()).hexdigest()


# 모델명·차원·판매명 해시가 모두 같은 기존 벡터를 판매명별로 돌려준다.
def cached(names):
    keys = ",".join(f"UNHEX('{sha(name)}')" for name in names)
    result = cache_sql(f"SELECT HEX(product_name),embedding FROM catalog_name_embeddings "
                       f"WHERE model_name='{MODEL}' AND dims={DIMS} AND name_sha IN ({keys});")
    return {bytes.fromhex(n).decode(): json.loads(v) for n, v in
            (line.split("\t", 1) for line in result.splitlines())}


# 요청 순서에 맞춰 검증된 벡터를 반환한다. 평가용 모델은 호출자가 지정한다.
def request_embeddings(names, key, model):
    uri = "https://api.openai.com/v1/embeddings"
    data = {"model": model, "input": names, "dimensions": DIMS, "encoding_format": "float"}
    request = urllib.request.Request(uri, json.dumps(data, ensure_ascii=False).encode(),
                                     headers={"Content-Type": "application/json", "Authorization": "Bearer " + key})
    with urllib.request.urlopen(request, timeout=50) as response:
        payload = json.load(response)
        if payload["model"] != model:
            raise ValueError("Unexpected embedding response model")
        items = sorted(payload["data"], key=lambda item: item["index"])
        if [item["index"] for item in items] != list(range(len(names))):
            raise ValueError("Unexpected embedding response indices")
        values = [item["embedding"] for item in items]
    if len(values) != len(names) or any(len(v) != DIMS or not all(math.isfinite(x) for x in v) for v in values):
        raise ValueError("Unexpected embedding response shape")
    return values


# 상품 색인용 벡터는 MySQL에 먼저 저장해 색인 실패 후에도 재사용한다.
def embed(names, key):
    values = request_embeddings(names, key, MODEL)
    rows = [f"('{MODEL}',{DIMS},UNHEX('{sha(name)}'),{sql_text(name)},{sql_text(json.dumps(v))})"
            for name, v in zip(names, values)]
    cache_sql("INSERT INTO catalog_name_embeddings VALUES " + ",".join(rows)
              + " ON DUPLICATE KEY UPDATE name_sha=catalog_name_embeddings.name_sha;")
    return dict(zip(names, values))


# 원본 해시와 상품명이 그대로이며 벡터가 비어 있는 문서에만 계산 결과를 쓴다.
def apply_updates(index, documents, vectors, digest):
    for start in range(0, len(documents), 250):
        lines = []
        for pid, name in documents[start:start + 250]:
            lines.append(json.dumps({"update": {"_id": pid, "retry_on_conflict": 3}}))
            lines.append(json.dumps({"script": {"source":
                "if (ctx._source.sourceHash == params.hash && ctx._source.productName == params.name "
                "&& ctx._source.vector == null) {ctx._source.vector = params.vec} else {ctx.op = 'noop'}",
                "params": {"hash": digest, "name": name, "vec": vectors[name]}}}, separators=(",", ":")))
        result = local_es("POST", "/" + index + "/_bulk", "\n".join(lines) + "\n", ndjson=True)
        if result["errors"]:
            raise RuntimeError("Bulk vector update failed. The source vectors are cached for the next run.")


# 도매 원본과 쇼핑 상품 ID를 대조해 벡터가 필요한 상품 ID들을 판매명별로 묶는다.
def catalog_groups(csv_path, digest, env, index):
    # Join by the source-derived UUID. A new product with a similar name must never be updated.
    id_to_name = {pid: bytes.fromhex(title).decode() for pid, title in
                  (line.split("\t") for line in mysql("SELECT BIN_TO_UUID(id),HEX(product_name) FROM product "
                      "WHERE product_status IN (\'ON_SALE\',\'DISCOUNTED\')", env).splitlines())}
    groups = defaultdict(list)
    for n, row in catalog_source_rows("wholesale", csv_path):
        name = row["판매상품명"]
        origin = f"{CATALOG['wholesale'][0]}#{digest}/{n}"
        pid = str(uuid5(NAMESPACE_URL, origin))
        if id_to_name.get(pid) == name:
            groups[name].append(pid)
    # Stable traversal when a previous run hit the daily quota. Read only IDs, never fetch full vectors.
    after = None
    while True:
        body = {"size": 5000, "_source": False, "sort": [{"productId": "asc"}],
                "query": {"bool": {"filter": [{"term": {"sourceHash": digest}}, {"exists": {"field": "vector"}}]}}}
        if after:
            body["search_after"] = after
        hits = local_es("POST", "/" + index + "/_search", body)["hits"]["hits"]
        if not hits:
            break
        for hit in hits:
            id_to_name.pop(hit["_id"], None)
        after = hits[-1]["sort"]
    return {name: pending for name, ids in groups.items() if (pending := [pid for pid in ids if pid in id_to_name])}


# 저장된 벡터부터 반영하고, 남은 판매명만 나누어 호출해 도매 카탈로그를 채운다.
def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("source", type=Path)
    args.add_argument("--mysql-env", type=Path, required=True)
    cfg = args.parse_args()
    digest = hashlib.sha256(cfg.source.read_bytes()).hexdigest()
    index = "product"
    if set(local_es("GET", "/product")) != {index}:
        raise ValueError("Migrate the product alias before embedding")
    secret = dict(line.split("=", 1) for line in cfg.mysql_env.read_text().splitlines() if "=" in line)
    env = dict(os.environ, MYSQL_PWD=secret["MYSQL_PASSWORD"])
    key = os.environ["OPENAI_API_KEY"]
    cache_sql("CREATE TABLE IF NOT EXISTS catalog_name_embeddings (model_name VARCHAR(64) NOT NULL, "
              "dims INT NOT NULL,name_sha BINARY(32) NOT NULL,product_name TEXT NOT NULL,embedding JSON NOT NULL,"
              "PRIMARY KEY(model_name,dims,name_sha)) ENGINE=InnoDB;")
    # 1. 원본 행과 실제 쇼핑 상품을 대조. 다른 데이터셋의 동명 상품에 벡터를 쓰지 않는다.
    groups = catalog_groups(cfg.source, digest, env, index)
    # 한도가 소진된 날에도 이미 만들어 둔 벡터는 새 판매 등록에 적용한다.
    known = cache_sql(f"SELECT HEX(product_name) FROM catalog_name_embeddings WHERE model_name='{MODEL}' "
                      f"AND dims={DIMS};")
    known_names = {bytes.fromhex(line).decode() for line in known.splitlines()}
    names = sorted(groups, key=lambda n: (n not in known_names, -len(groups[n]), n))
    total = sum(map(len, groups.values()))
    print(f"pending: {len(names)} original titles for {total} product documents", flush=True)
    processed = 0
    for start in range(0, len(names), 32):
        batch = names[start:start + 32]
        # 2. 이름별 임베딩을 재사용. 같은 이름으로 등록된 여러 상품은 모델을 한 번만 부른다.
        vectors = cached(batch)
        missing = [n for n in batch if n not in vectors]
        if missing:
            try:
                vectors.update(embed(missing, key))
            except urllib.error.HTTPError as exc:
                print(f"OpenAI HTTP {exc.code}; completed documents {processed}/{total}", flush=True)
                raise SystemExit(2) from None
        docs = [(pid, n) for n in batch for pid in groups[n]]
        # 3. 해당 원본의 개별 문서에 반영. 이미 받은 벡터는 실패 뒤에도 로컬 DB에서 재사용한다.
        apply_updates(index, docs, vectors, digest)
        processed += len(docs)
        if start % 320 == 0 or processed == total:
            print(f"completed {processed}/{total} documents", flush=True)
    local_es("POST", "/" + index + "/_refresh")


if __name__ == "__main__":
    main()
