"""Seed the isolated local shopping DB and its ES product index from the wholesale CSV.

python3 prepare_catalog.py PRODUCTS_CSV --mysql-env PATH_TO_LOCAL_MYSQL_ENV
All source rows are retained by import_source.py. Product categories and non-product exclusions come from the reviewed representative manifest.
Only the newest saleable listing for each exact name is published. Same-day ties keep the first CSV row.
Publishing uses no LLM or embedding calls. Existing product vectors survive a repeat import.
"""
import argparse
from collections import Counter
import csv
from datetime import date
import hashlib
import json
import os
from pathlib import Path
import subprocess
from uuid import NAMESPACE_URL, UUID, uuid5

from import_source import CATALOG, existing_es, local_es, rows_for, sql_text

SOURCE = CATALOG["wholesale"][0]
BATCH_SIZE = 500


def mysql(query, env):
    args = ["mysql", "--protocol=tcp", "-h", "127.0.0.1", "-P", "13307", "-u", "baro_recipe_app",
            "--default-character-set=utf8mb4", "-BN", "baro_shopping"]
    return subprocess.run(args, env=env, input=query, text=True, capture_output=True, check=True).stdout


def mapping():
    settings_path = Path(__file__).resolve().parents[2] / "src/main/resources/settings/autocomplete-analyzer.json"
    settings = json.loads(settings_path.read_text())
    settings.update(number_of_replicas=0)
    properties = {key: {"type": "keyword"} for key in ("productId", "productCategoryId", "productCategoryCode",
        "productCategoryName", "status", "sourceHash")}
    properties.update(
        description={"type": "text", "index": False}, sourceRow={"type": "integer"}, price={"type": "long"}, updatedAt={"type": "date"},
        vector={"type": "dense_vector", "dims": 768},
        productName={"type": "text", "analyzer": "nori", "fields": {
            "word": {"type": "text", "analyzer": "standard"},
            "ac": {"type": "text", "analyzer": "autocomplete_analyzer", "search_analyzer": "standard"}}})
    return {"settings": settings, "mappings": {"properties": properties}}


def category_id(path):
    # The shopping path has an identity independent of its source commodity.
    return uuid5(NAMESPACE_URL, "barofarm:shopping:category/" + "/".join(path))


def classify(chosen, path):
    by_id = {listing[0]["productId"]: listing for listing in chosen.values()}
    excluded, paths = [], set()
    with path.open(encoding="utf-8-sig", newline="") as stream:
        reader = csv.DictReader(stream)
        if reader.fieldnames != ["상품ID", "판매상품명", "대분류", "중분류"]:
            raise ValueError("Unexpected category CSV columns")
        for row in reader:
            pid = row["상품ID"]
            listing = by_id.pop(pid, None)
            if listing is None or listing[0]["productName"] != row["판매상품명"]:
                raise ValueError("Unknown, repeated or renamed category CSV product: " + pid)
            parent, leaf = row["대분류"], row["중분류"]
            if not all(v.strip() == v and 0 < len(v) <= 50 and "/" not in v for v in (parent, leaf)):
                raise ValueError("Invalid category path: " + pid)
            if parent == "판매 제외":
                excluded.append(listing)
                del chosen[listing[0]["productName"]]
                continue
            path_key = (parent, leaf)
            paths.add(path_key)
            cid = category_id(path_key)
            listing[0].update(productCategoryId=str(cid), productCategoryName=leaf,
                              productCategoryCode="SHOP_" + cid.hex.upper())
    if by_id or not paths:
        raise ValueError(f"Incomplete category CSV: {len(by_id)} representatives missing")
    return paths, excluded


def save_categories(paths, env):
    roots = {(parent,) for parent, _ in paths}
    values = []
    for path in sorted(roots) + sorted(paths):
        cid = category_id(path)
        parent_sql = "NULL" if len(path) == 1 else f"X'{category_id(path[:1]).hex}'"
        values.append(f"(X'{cid.hex}',NOW(),NOW(),{sql_text(path[-1])},'SHOP_{cid.hex.upper()}',"
                      f"{parent_sql},{len(path)-1},0)")
    mysql("INSERT INTO categories(id,created_at,updated_at,name,code,parent_id,level,sort_order) VALUES "
          + ",".join(values) + " ON DUPLICATE KEY UPDATE id=categories.id;", env)


def withdraw_nonproducts(excluded, index, env):
    if not excluded:
        return 0
    values = []
    for doc, inventory_id, quantity, _ in excluded:
        values.append(f"(X'{UUID(doc['productId']).hex}',{sql_text(doc['productName'])},"
                      f"X'{UUID(inventory_id).hex}',{quantity})")
    # This DB belongs to the local recipe seed. Preserve each referenced or changed record as HIDDEN.
    # Stored identity and original stock must still match before the inventory or product can be removed.
    sql = """CREATE TEMPORARY TABLE withdrawn (
        id binary(16) PRIMARY KEY, title varchar(50), inventory_id binary(16), stock bigint);
        INSERT INTO withdrawn VALUES """ + ",".join(values) + """;
        CREATE TEMPORARY TABLE removable(id binary(16) PRIMARY KEY);
        CREATE TEMPORARY TABLE verified(valid tinyint CHECK(valid=1));
        SET TRANSACTION ISOLATION LEVEL SERIALIZABLE;
        START TRANSACTION;
        INSERT INTO verified SELECT NOT EXISTS(SELECT 1 FROM withdrawn w JOIN product p ON w.id=p.id
        WHERE BINARY w.title<>BINARY p.product_name);
        INSERT INTO removable SELECT w.id FROM withdrawn w JOIN product p ON w.id=p.id
        JOIN inventory i ON i.product_id=p.id AND i.id=w.inventory_id
        WHERE BINARY p.product_name=BINARY w.title AND i.quantity=w.stock AND i.reserved_quantity=0
        AND i.version=0 AND i.unit=1
        AND NOT EXISTS(SELECT 1 FROM inventory j WHERE j.product_id=p.id AND j.id<>i.id)
        AND NOT EXISTS(SELECT 1 FROM cart_item c WHERE c.product_id=p.id OR c.inventory_id=i.id)
        -- The order-to-stock reference lives on the reservation; outbox events identify only an order.
        AND NOT EXISTS(SELECT 1 FROM inventory_reservation r WHERE r.inventory_id=i.id)
        AND NOT EXISTS(SELECT 1 FROM product_image img WHERE img.product_id=p.id)
        AND NOT EXISTS(SELECT 1 FROM product_review_summary s WHERE s.product_id=p.id);
        DELETE i FROM inventory i JOIN removable r ON r.id=i.product_id;
        DELETE p FROM product p JOIN removable r ON r.id=p.id;
        UPDATE product p JOIN withdrawn w ON w.id=p.id SET p.product_status='HIDDEN'
        WHERE BINARY p.product_name=BINARY w.title;
        COMMIT;
        SELECT BIN_TO_UUID(p.id),HEX(p.product_name),p.product_status
        FROM product p JOIN withdrawn w ON p.id=w.id;"""
    remain = mysql(sql, env).splitlines()
    by_id = {listing[0]["productId"]: listing[0]["productName"] for listing in excluded}
    for line in remain:
        pid, title, status = line.split("\t")
        if bytes.fromhex(title).decode() != by_id[pid] or status != "HIDDEN":
            raise RuntimeError("Excluded shopping product identity changed: " + pid)
    for pos in range(0, len(excluded), BATCH_SIZE):
        lines = [json.dumps({"delete": {"_id": doc["productId"]}}) for doc, *_ in excluded[pos:pos+BATCH_SIZE]]
        response = local_es("POST", f"/{index}/_bulk", "\n".join(lines)+"\n", ndjson=True)
        if any(item["delete"]["status"] not in (200, 404) for item in response["items"]):
            raise RuntimeError("Could not withdraw excluded search documents. Rerun the same import.")
    return len(remain)


def retire_categories(old_items, active_paths, env):
    ids = [uuid5(NAMESPACE_URL, SOURCE + "/category/" + name) for name in old_items]
    # Only remove obsolete seed-owned categories without products or children.
    allowed = ",".join(f"X'{uid.hex}'" for uid in ids)
    active = {category_id(path) for path in active_paths} | {category_id((p,)) for p, _ in active_paths}
    in_use = ",".join(f"X'{uid.hex}'" for uid in active)
    target = f"(c.id IN ({allowed}) OR c.code REGEXP '^SHOP_[0-9A-F]{{32}}$')"
    cleanup = ("DELETE c FROM categories c LEFT JOIN product p ON p.category_id=c.id "
               "LEFT JOIN categories child ON child.parent_id=c.id WHERE p.id IS NULL AND child.id IS NULL "
               f"AND {target} AND c.id NOT IN ({in_use});")
    mysql("START TRANSACTION;" + cleanup + cleanup + "COMMIT;", env)


def prepare(row, number, digest):
    item = row["품목"].strip()
    if not item or len(item) > 50:
        raise ValueError("missing_or_invalid_source_item")
    supplier = row["판매자 사업자등록번호"].strip()
    if not supplier:
        raise ValueError("missing_source_seller")
    seller_id = uuid5(NAMESPACE_URL, SOURCE + "/seller/" + supplier)
    name = row["판매상품명"]
    if not name.strip() or len(name) > 50:
        raise ValueError("invalid_title_length")
    try:
        price, quantity = (int(row[k]) for k in ("판매단가", "판매가능수량"))
        registered = date.fromisoformat(row["상품등록일자"])
    except ValueError:
        raise ValueError("invalid_price_stock_or_date") from None
    if not 0 <= price <= 1_000_000_000 or not 0 <= quantity < 2**63:
        raise ValueError("price_or_stock_out_of_range")
    route = f"{CATALOG['wholesale'][0]}#{digest}/{number}"
    doc = {"productId": str(uuid5(NAMESPACE_URL, route)), "productName": name, "price": price,
           "status": "ON_SALE" if quantity > 0 else "SOLD_OUT", "updatedAt": registered.isoformat()+"T00:00:00+09:00",
           "sourceHash": digest,
           "sourceRow": number}
    return doc, str(uuid5(NAMESPACE_URL, route+"/inventory")), quantity, seller_id


def flush(batch, index, env):
    products, stocks = [], []
    for doc, inventory_id, quantity, seller_id in batch:
        pid = UUID(doc["productId"]).hex
        date_sql = "'" + doc["updatedAt"][:10] + "'"
        description = sql_text("로컬 개발용 도매 자료 등록 행 " + str(doc["sourceRow"]))
        products.append(f"(X'{pid}',{date_sql},{date_sql},{description},{doc['price']},"
                        f"{sql_text(doc['productName'])},'{doc['status']}',X'{seller_id.hex}',"
                        f"X'{UUID(doc['productCategoryId']).hex}')")
        stocks.append(f"(X'{UUID(inventory_id).hex}',{date_sql},{date_sql},X'{pid}',{quantity},0,1,0)")
    sql = ("START TRANSACTION;\nINSERT INTO product(id,created_at,updated_at,description,price,product_name,"
           "product_status,seller_id,category_id) VALUES " + ",".join(products)
           + " ON DUPLICATE KEY UPDATE category_id=VALUES(category_id);\n"
           + "INSERT INTO inventory(id,created_at,updated_at,product_id,quantity,reserved_quantity,unit,version) VALUES "
           + ",".join(stocks) + " ON DUPLICATE KEY UPDATE id=inventory.id;\nCOMMIT;")
    # [1단계: 쇼핑 DB의 상품·재고 저장] 재실행할 때 기존 가격과 재고를 덮어쓰지 않는다.
    ids = ",".join(f"X'{UUID(doc['productId']).hex}'" for doc, *_ in batch)
    sql += (
        "SELECT BIN_TO_UUID(p.id),HEX(p.product_name),p.price,p.product_status,BIN_TO_UUID(c.id),"
        "c.code,HEX(c.name),i.quantity-i.reserved_quantity FROM product p "
        "JOIN categories c ON c.id=p.category_id JOIN inventory i ON i.product_id=p.id "
        f"WHERE p.id IN ({ids});"
    )
    stored = {row[0]: row[1:] for row in (line.split("\t") for line in mysql(sql, env).splitlines())}
    if len(stored) != len(batch):
        raise RuntimeError("Missing matching shopping product, inventory or category")

    # [2단계: 확인된 쇼핑 데이터 색인] 문서 부분 갱신으로 이후 생성된 임베딩을 보존한다.
    lines = []
    for doc, *_ in batch:
        title, price, status, category_id, code, category_name, available = stored[doc["productId"]]
        if bytes.fromhex(title).decode() != doc["productName"] or category_id != doc["productCategoryId"]:
            raise RuntimeError("Catalog identity changed after import: " + doc["productId"])
        doc.update(price=int(price), status="SOLD_OUT" if int(available) <= 0 else status,
                   productCategoryCode=code, productCategoryName=bytes.fromhex(category_name).decode())
        lines.append(json.dumps({"update": {"_id": doc["productId"]}}))
        lines.append(json.dumps({"doc": doc, "doc_as_upsert": True}, ensure_ascii=False))
    result = local_es("POST", f"/{index}/_bulk", "\n".join(lines)+"\n", ndjson=True)
    if result["errors"]:
        failure = next(item["update"]["error"] for item in result["items"] if "error" in item["update"])
        raise RuntimeError(f"ES batch failed at source row {batch[0][0]['sourceRow']}: {failure}")
    batch.clear()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv_file", type=Path)
    parser.add_argument("--mysql-env", required=True, type=Path)
    parser.add_argument("--categories", type=Path, default=Path(__file__).resolve().parents[2]
                        / "data/recommendations/product-shopping-categories.csv")
    args = parser.parse_args()
    digest = hashlib.sha256(args.csv_file.read_bytes()).hexdigest()
    secret = dict(line.split("=", 1) for line in args.mysql_env.read_text().splitlines() if "=" in line)
    env = dict(os.environ, MYSQL_PWD=secret["MYSQL_PASSWORD"])
    index = "product-wholesale-v2-" + digest[:24]
    # [2단계: 검색 준비] 최초에는 적재 뒤 공개한다. 재실행은 같은 인덱스를 부분 갱신한다.
    aliases = existing_es("/_alias/product")
    if any(not name.startswith("product-wholesale-") for name in aliases):
        raise RuntimeError("product alias belongs to a different catalog")
    if not aliases and existing_es("/product"):
        raise RuntimeError("Existing product is a concrete index; inspect it before replacement")
    counts = Counter()
    omitted = Counter()
    chosen = {}
    old_items = set()
    # 원본 순서대로 읽으면 등록일이 같은 두 행에서는 처음 고른 행이 남는다.
    for number, row in enumerate(rows_for("wholesale", args.csv_file),1):
        counts["raw_rows"] += 1
        old_items.add(row["품목"].strip())
        try:
            listing = prepare(row,number,digest)
        except ValueError as error:
            omitted[str(error)] += 1
            continue
        doc = listing[0]
        if listing[2] <= 0:
            omitted["unavailable"] += 1
            continue
        name = doc["productName"]
        previous = chosen.get(name)
        if previous is None or previous[0]["updatedAt"] < doc["updatedAt"]:
            chosen[name] = listing
    paths, excluded = classify(chosen, args.categories)
    save_categories(paths, env)
    if not existing_es("/"+index):
        local_es("PUT","/"+index,mapping())
    # 동일 스냅샷을 새 매핑으로 옮길 때 이미 계산한 벡터를 포함한 상품 문서를 먼저 복사한다.
    previous = "product-wholesale-v1-" + digest[:24]
    if previous in aliases:
        copied = local_es("POST", "/_reindex?refresh=true", {
            "source": {"index": previous, "_source": {"excludes": ["ingredientName", "listedItem", "purchaseMatchName"]}},
            "dest": {"index": index}})
        if copied.get("timed_out") or copied.get("failures"):
            raise RuntimeError("Product index migration incomplete; aliases still point to the previous catalog")
        vectors = {"query": {"exists": {"field": "vector"}}}
        if local_es("POST", f"/{previous}/_count", vectors)["count"] != local_es("POST", f"/{index}/_count", vectors)["count"]:
            raise RuntimeError("Embedding count changed during migration")
    counts["excluded_nonproducts"] = len(excluded)
    counts["hidden_referenced_or_changed"] = withdraw_nonproducts(excluded, index, env)
    counts["eligible_rows"] = len(chosen)
    batch = []
    for listing in chosen.values():
        batch.append(listing)
        if len(batch) >= BATCH_SIZE:
            flush(batch,index,env)
    if batch:
        flush(batch,index,env)
    # [4단계: 공개] 전체 원본의 포함 수와 실제 문서 수가 일치하면 검색 별칭을 연결한다.
    local_es("POST",f"/{index}/_refresh")
    es_count = local_es("GET",f"/{index}/_count")["count"]
    if not es_count or es_count != counts["eligible_rows"]:
        raise RuntimeError(f"ES count mismatch: {es_count} vs {counts['eligible_rows']}")
    if set(aliases)!={index}:
        actions = [{"remove":{"index":name,"alias":"product"}} for name in aliases if name!=index]
        actions.append({"add":{"index":index,"alias":"product"}})
        similar = "similar-product-catalog"
        targets = existing_es("/_alias/" + similar)
        if targets:
            if not set(targets).issubset(aliases):
                raise RuntimeError("Recommendation alias belongs to a different catalog")
            actions.extend({"remove": {"index": target, "alias": similar}} for target in targets)
            selection = {"bool": {"filter": [
                {"term": {"sourceHash": digest}},
                {"terms": {"sourceRow": [entry[0]["sourceRow"] for entry in chosen.values()]}},
                {"terms": {"status": ["ON_SALE", "DISCOUNTED"]}}]}}
            actions.append({"add": {"index": index, "alias": similar, "filter": selection, "is_write_index": False}})
        local_es("POST","/_aliases",{"actions":actions})
    retire_categories(old_items, paths, env)
    print(json.dumps({"source_hash":digest, "index":index, "counts":dict(counts), "exclusions":dict(omitted),
                      "shopping_categories":len(paths)+len({p for p, _ in paths}), "distinct_included_titles":len(chosen),"indexed_rows":es_count},ensure_ascii=False))

if __name__=="__main__":
    main()
