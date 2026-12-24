"""Record local recipe HTTP traces without launching an experiment."""
import re
import sys
from time import sleep

from .evidence import ROOT, digest, read

sys.path.insert(0, str(ROOT / "scripts/local"))
from shopping_cart import local_http, shopping_sql

SHOP = 'http://127.0.0.1:18083/api/v1'


class PaidGuard:
    reason = None

    def observe(self, row):
        trace = row.get("trace")
        if not trace:
            self.reason = "missing_trace"
            return
        self.reason = next((v for v in trace.get("failures", []) if ":provider_4" in v), None)


class LocalApi:
    trace_id = None

    def __init__(self):
        self.calls = []

    def __call__(self, url, method="GET", owner=None, payload=None):
        ai = "/recommendations/recipes/" in url
        self.calls.append([method, url.split("/api/v1/")[1].replace(str(owner),"{owner}"), digest(payload)])
        return local_http(url, method, owner, payload, trace_id=self.trace_id if ai else None)


def enrich(row, folder, catalog):
    if row["status"] != "RECEIVED":
        return
    path = folder / (row["traceId"] + ".json")
    for _ in range(100):
        if path.exists() and path.stat().st_size:
            break
        sleep(.01)
    trace = read(path) if path.exists() else {}
    row["trace"] = trace
    for stage, kind in (("interpret", "RecipeInterpretation"), ("choose", "SourceSelection")):
        attempts = [m for m in trace.get("models", []) if m["stage"] == stage and m.get("attempted", True)]
        logs = [line for line in trace.get("logs", []) if line.startswith(f"recipe.model type={kind} ")]
        # 같은 요청 스레드에서 호출 순서대로 남긴 로그다. 어느 호출이 빠졌는지 모르면 비용을 추정하지 않는다.
        if len(attempts) != len(logs):
            continue
        for model, log in zip(attempts, logs):
            usage = re.search(r"model=(\S+) promptTokens=(\d+) completionTokens=(\d+)\b", log)
            if usage:
                prompt, completion = int(usage[2]), int(usage[3])
                model.update(model=usage[1], prompt=prompt, completion=completion,
                             costUSD=(prompt * .1 + completion * .5) / 1e6)
    if "version" in trace and trace["version"] != catalog["meta"]["version"]:
        raise ValueError("unconfirmed dictionary version")
    d = row["response"]
    if d["reason"] != "OK":
        row["origin"] = "template"
    elif (trace.get("choice") or {}).get("answer") == d["answer"]:
        row["origin"] = "free"
    rid = (d.get("source") or {}).get("recipeId")
    if rid:
        row["source"] = catalog["recipe"][rid]
    ids = set(row["cart"]) | {p["productId"] for g in d["missingRecommendations"] for p in g["products"]}
    row["products"] = {p:catalog["product"][p] for p in ids if p in catalog["product"]}
