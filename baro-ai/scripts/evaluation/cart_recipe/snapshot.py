"""Read only the evidence needed for grading. No scroll state or writes to ES."""
from urllib.request import Request, urlopen
from urllib.error import HTTPError
import json

from .evidence import RUNS, digest, write

CATALOG = RUNS / "catalog.json"


def check_lock(expected, observed):
    if expected != observed:
        changed = [k for k in expected.keys() | observed.keys() if expected.get(k) != observed.get(k)]
        raise ValueError("comparison drift: " + ", ".join(sorted(changed)))


def catalog_lock(data):
    for name, key in (("product", "productId"), ("recipe", "recipeId")):
        if any(i != r[key] for i, r in data[name].items()):
            raise ValueError("catalog id mismatch")
        check_lock(data["meta"][name], dict(count=len(data[name]), hash=digest(data[name])))
    return {k: data["meta"][k] for k in ("version", "index", "alias", "recipe", "product")} | {
        "groups": digest(data["names"])}


def es(path, body=None):
    req = Request("http://127.0.0.1:19200/" + path, data=json.dumps(body).encode() if body else None,
                  headers={"Content-Type": "application/json"}, method="GET")
    with urlopen(req, timeout=30) as response:
        return json.load(response)


def scan(index, fields):
    query = {"size": 1000, "_source": fields, "sort": [fields[0]], "track_total_hits": True}
    result = {}
    while True:
        page = es(index + "/_search", query)
        if page["timed_out"] or page["_shards"]["failed"]:
            raise ValueError("incomplete snapshot")
        hits = page["hits"]["hits"]
        for h in hits:
            d = h["_source"]
            result[d[fields[0]]] = d
        if not hits or len(hits) < query["size"]:
            if page["hits"]["total"]["value"] != len(result):
                raise ValueError("snapshot count mismatch")
            return result
        query["search_after"] = hits[-1]["sort"]


def snapshot():
    alias = es("ingredient-alias/_source/current")
    if not alias.get("version") or alias["delta"]["schema"] != 3:
        raise ValueError("published dictionary unavailable")
    if es("ingredient-alias-pending/_count")["count"]:
        raise ValueError("alias update pending")
    data = {"names": [g["names"] for g in alias["groups"]]}
    meta = {"alias": digest(alias), "version": alias["version"], "index": sorted(es("_alias/recipe"))}
    recipe = ["recipeId", "title", "ingredientsText", "steps", "ingredientEvidence", "stepIngredientEvidence",
              "ingredientKeys", "stepIngredientKeys", "sourceKind", "servingCount"]
    product = ["productId", "productName", "status", "price", "normalizedIngredientName",
               "ingredientNormalization", "updatedAt", "productCategoryName"]
    for index, fields in [("recipe", recipe), ("recipe-user", recipe), ("product", product)]:
        try:
            docs = scan(index, fields)
        except HTTPError as e:
            if index != "recipe-user" or e.code != 404:
                raise
            meta["noUserIndex"] = True
            docs = {}
        data[index] = docs
        meta[index] = {"count": len(docs), "hash": digest(docs)}
    data["meta"] = meta
    return data


if __name__ == "__main__":
    data = snapshot()
    write(RUNS / "catalog.json", data)
    print(data["meta"])
