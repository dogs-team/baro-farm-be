"""Freeze source-backed local evaluation baskets and replay strictly against their index.

Prepare a local JSON file with {"cases":{"dev":[[["commodity"],null]], "holdout":[...]}}
and an optional aliases object. Use grade-and-package independent source commodities.
python3 evaluate_baskets.py freeze --cases baro-ai/build/cartrecipe-evaluation-cases.json
python3 evaluate_baskets.py retrieval
python3 evaluate_baskets.py cart-rules
python3 evaluate_baskets.py score observed-endpoint-traces.jsonl
python3 evaluate_baskets.py --dir baro-ai/build/card-evidence-check card-fixtures
python3 evaluate_baskets.py --dir baro-ai/build/card-evidence-check card-probe --jar YOUR_BUILT_BARO_AI_JAR

Optional trace JSONL from the real endpoint/instrumentation: caseId, turn (1-based), run
(1-based), arm ("baseline" or "rag"), reason, elapsedMs and optional inputTokens/outputTokens.
Optional common fields: recipeName, stages (latency, errors, retries), modelVersion, costUsd,
and review (human boolean usesBasket and meetsConditions). For rag provide recipeIndex,
candidateIds, selectedId, evidenceSteps (objects with number/text) and
cards (objects with ingredient/productId). Unknown metrics remain unmeasured. All artifacts
stay under baro-ai/build; neither reference labels nor previous answers enter search inputs.
"""
import argparse
from zipfile import ZipFile
import ast
import csv
from datetime import datetime, timezone
from collections import Counter, defaultdict
from contextlib import contextmanager
import hashlib
import json
import re
from pathlib import Path
from statistics import median
import tempfile
import subprocess
from time import perf_counter, sleep
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4

from import_source import local_es, recipe_document, recipes_from_mysql

# 평가 파일은 운영 검색이나 제품 시드가 읽지 않는 빌드 디렉터리에 둔다.
ROOT = Path(__file__).resolve().parents[2]
DEFAULT_DIR = ROOT / "build/cartrecipe-evaluation"
# Keep held-out group names and acceptable IDs in local evaluation artifacts.
CASE_FILE = ROOT / "build/cartrecipe-evaluation-cases.json"
# 검색 당시 판매 중인 상품만 실제 상세 페이지와 대조한다.
ACTIVE = ["ON_SALE", "DISCOUNTED"]
# 원본 행에는 없는 게시 시점 추출값. 원문 비교에서는 인분·팁 등 제공처별 필드를 모두 보존한다.
DERIVED_RECIPE_FIELDS = {"normalizationVersion", "ingredientKeys", "stepIngredientKeys",
                         "ingredientEvidence", "stepIngredientEvidence"}


def original_recipe(doc):
    return {k: v for k, v in doc.items() if k not in DERIVED_RECIPE_FIELDS}


# 동결한 입력·판정표·실험 결과에 공통으로 쓰는 JSON 파일을 읽는다.
def read(path):
    return json.loads(path.read_text())


# 한글을 보존한 JSON으로 평가 산출물을 저장한다.
def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")


# 품목명과 평가용 별칭의 합집합을 만들어 원문 대조에 쓴다.
def terms(values, aliases):
    return {word for v in values for word in [v, *aliases.get(v, [])]}


# 서비스가 읽는 이름은 단일 실제 인덱스나 별칭일 수 있다. 평가에는 물리 인덱스명을 기록한다.
def index_for(alias):
    targets = list(local_es("GET", "/" + alias + "/_mapping"))
    if len(targets) != 1:
        raise ValueError(f"Expected one target for {alias}")
    return targets[0]


# 원문을 ID순으로 끝까지 읽어 레시피 ID별 문서 사전을 만든다.
def documents(index):
    result, after = {}, None
    while True:
        body = {"size": 500, "query": {"match_all": {}}, "sort": [{"recipeId": "asc"}]}
        if after:
            body["search_after"] = after
        hits = local_es("POST", f"/{index}/_search", body)["hits"]["hits"]
        if not hits:
            return result
        for hit in hits:
            doc = hit["_source"]
            if hit["_id"] != doc["recipeId"] or hit["_id"] in result:
                raise ValueError("Invalid recipe ID in the source snapshot")
            result[hit["_id"]] = doc
        after = hits[-1]["sort"]


# 색인 문서를 같은 파일 해시와 행 번호의 MySQL 원본에서 재구성한 결과와 대조한다.
def check_originals(docs):
    # 색인 문서를 원본 DB에서 재구성해 대조한다.
    groups = defaultdict(dict)
    for doc in docs.values():
        group = groups[(doc["sourceKind"], doc["sourceHash"])]
        if doc["sourceRow"] in group:
            raise ValueError("Two indexed recipes refer to the same source row")
        group[doc["sourceRow"]] = original_recipe(doc)
    for (kind, digest), expected in groups.items():
        for row_id, raw in recipes_from_mysql(kind, digest):
            if row_id in expected:
                assembled = recipe_document(kind, digest, row_id, raw)
                if assembled != expected.pop(row_id):
                    raise ValueError(f"Source mismatch in {kind}, row {row_id}")
        if expected:
            raise ValueError("Missing source rows in MySQL")


# 평가용 상품의 판매명과 원본 행을 확인할 도매 대표 상품 CSV를 읽는다.
def catalog_reference():
    with (ROOT / "data/recommendations/wholesale-products.csv").open(encoding="utf-8-sig", newline="") as stream:
        return list(csv.DictReader(stream))


# 품목에 속한 판매 상품 한 개를 고르고, 대표 상품 CSV·검색 문서·쇼핑 상세가 일치하는지 확인한다.
def select_product(index, item, catalog, required_key=None):
    # Select by the archived source record, then verify that the same SKU is still available.
    rows = {r["상품ID"]: r for r in catalog if r["품목"] == item}
    filters = [{"ids": {"values": list(rows)}}, {"terms": {"status": ACTIVE}}]
    if required_key is not None:
        filters.append({"term": {"normalizedIngredientName": required_key}})
    body = {"size": 1, "_source": ["productId", "productName", "sourceHash", "sourceRow", "status",
                                  "normalizedIngredientName"],
            "query": {"bool": {"filter": filters}},
            "sort": [{"sourceRow": "asc"}, {"productId": "asc"}]}
    hits = local_es("POST", f"/{index}/_search", body)["hits"]["hits"]
    if not hits:
        raise ValueError("No actual on-sale product for selected group: " + item)
    prod = hits[0]["_source"]
    row = rows[prod["productId"]]
    if (prod["productName"], prod["sourceRow"]) != (row["판매상품명"], int(row["원본행"])):
        raise ValueError("Catalog reference and indexed sale disagree")
    _, response = local_http("http://127.0.0.1:18083/api/v1/products/" + prod["productId"])
    detail = response["data"]
    if (detail["id"], detail["productName"], detail["productStatus"]) != (
            prod["productId"], prod["productName"], prod["status"]):
        raise ValueError("ES product and shopping detail disagree")
    return {**prod, "listedItem": item}  # evaluation-only historical retrieval control


# Fixed before the live call. Each expected decision is about the sale itself.
CARD_CASES = {
    "깐메추리알": [("107508ed-837b-519a-a862-7635064443d6", False),
                 ("d7f80f64-e619-5a47-9fc0-c1408914d9a8", True)],
    "홍고추": [("59422e70-06ef-5591-8d9c-3d00aea9a7a4", True),
             ("13b93281-e1ac-5eeb-9f62-3f6edde6efd5", False)],
    "고구마": [("8b2ca518-947e-5194-aa31-be32795410b5", False),
             ("8ca1adc2-36fe-5179-aba8-648fc99b5b46", True)],
    "닭가슴살": [("400d2712-dd3b-592e-99b1-28d525a5fb8d", False),
               ("edfc94c6-63d2-5337-82d2-3fb53cc05fdf", False)],
}


# Garlic was included in the phase-one few-shot. Keep it as a development control.
FOLLOWUP_CASES = {
    "다진마늘": [("531e1b7d-2167-56ca-abd8-f485c833f553", True),
               ("f495f250-e20f-5df0-9e70-b303a2fb4fd3", False)],
    "냉동산딸기": [("72568621-f581-59ff-baee-eb859e9f5e1e", False),
                 ("d6b0ca20-59d4-59c2-99ea-0b93bf9e4de1", True)],
    "껍질 벗긴 생강": [("27f73027-9c74-51f4-985e-70e5b11d5ff4", True),
                    ("4c1da104-16ec-5bbb-80c4-cc2d5480a0e1", False)],
    "볶은 참깨": [("82f5dd3b-aabd-5143-8850-8c1aa6535348", False),
                ("55bac552-d398-53bc-82ef-6fcd9d69dd13", False)],
}


FISH_RECIPE_ID = "EXPERT:1cba09b91a5b0491e13bff37fac44c6eb6d1d3f0145a7d7433d4011cd6707af2"
FISH_CASES = {"생강": [("d8d6c484-428a-56cc-867a-6f310509c306", True),
                      ("18d993b7-a35d-5160-b410-a433ea06d33a", True)]}


# Prejudged product IDs from the search service's real first page.
RETRIEVED_LABELS = {
    "깐메추리알": {"b6031818-7be8-5057-9671-399e07a440a9": False,
                "acd83d59-aa9b-53d4-887b-04f36baf8d3f": False},
    "홍고추": {"59422e70-06ef-5591-8d9c-3d00aea9a7a4": True,
             "5187e345-602c-517c-a918-8451a16cca00": True},
    "고구마": {"4d7c83d5-4a58-53b8-b6fa-a7defa43b935": True,
             "8ca1adc2-36fe-5179-aba8-648fc99b5b46": True},
    "닭가슴살": {"26fbc805-3d6d-5a52-8b71-a138432fb54d": True,
               "17bf718f-2377-5f8f-a8dd-80786024068f": False},
}


# These frozen candidates can be prepared into the requested ingredient.
PREPARABLE_CARDS = {
    "깐메추리알": {"b6031818-7be8-5057-9671-399e07a440a9", "acd83d59-aa9b-53d4-887b-04f36baf8d3f"},
    "다진마늘": {"f495f250-e20f-5df0-9e70-b303a2fb4fd3"},
    "볶은 참깨": {"82f5dd3b-aabd-5143-8850-8c1aa6535348"},
}


# 미리 판정한 구매 가능 후보에 집에서 손질해 쓸 수 있는 후보를 조건에 따라 포함한다.
def expected_cards(term, pairs, ready_only):
    preparable = set() if ready_only and term == "깐메추리알" else PREPARABLE_CARDS.get(term, set())
    return sorted(pid for pid, fits in pairs if fits or pid in preparable)


# 재료별 기대 ID와 실제 노출 ID를 대조해 노출·오추천·누락 건수를 센다.
def card_metrics(expected, selected):
    wrong = missed = 0
    for key, wanted in expected.items():
        found = {card["productId"] for card in selected[key]}
        wrong += len(found - set(wanted))
        missed += len(set(wanted) - found)
    return {"shown": sum(map(len, selected.values())), "wrong": wrong, "missed": missed}


# 판매명 문자열만 대조하는 비교 방식을 실행해 모델 판정 결과와 비교할 후보 목록을 만든다.
def server_only_cards(groups, restricted_terms):
    # Comparison policy frozen before inference. The fixture supplies the explicit
    # ingredient scope; this measures product matching, not chat interpretation.
    output = {}
    for group in groups:
        term = group["searchTerm"]
        output[group["ingredientId"]] = [
            {"productId": p["productId"]} for p in group["candidates"]
            if term not in restricted_terms and term in [part.strip() for part in p["rawName"].split("/")]
        ]
    return output


# 후보별로 모델의 선택과 서버의 최종 노출 여부를 연결해 누락·중복·인용 거절 사유를 구분한다.
def purchase_trace(groups, observation):
    raw = observation["modelOutput"]
    results = (raw or {}).get("results") or []
    trace = []
    for group in groups:
        key = group["ingredientId"]
        accepted = {card["productId"] for card in observation["selected"].get(key, [])}
        decisions = [d for g in results if g and g.get("ingredientId") == key
                     for d in (g.get("decisions") or []) if d]
        for candidate in group["candidates"]:
            pid = candidate["productId"]
            returned = [d for d in decisions if d.get("productId") == pid]
            selected = returned[0].get("selected") if len(returned) == 1 else None
            if raw is None:
                outcome = "no_parsed_model_response"
            elif not returned:
                outcome = "missing_candidate_decision"
            elif len(returned) > 1:
                outcome = "duplicate_candidate_decision"
            elif key not in observation["selected"]:
                outcome = "server_rejected_group_contract"
            elif pid in accepted:
                outcome = "shown"
            elif selected is False:
                outcome = "model_skipped"
            else:
                outcome = "server_rejected_evidence"
            trace.append({"ingredientId": key, "productId": pid, "modelSelected": selected,
                          "shown": pid in accepted, "outcome": outcome})
    return trace


# 실제 쇼핑 상품과 색인을 대조한 뒤 모델 입력과 기대 판정을 별도 파일에 고정한다.
def write_card_fixtures(folder, case_set):
    group_inputs, expected = [], {}
    index = index_for("product")
    for ordinal, (term, pairs) in enumerate(case_set.items(), start=1):
        group_id = f"m{ordinal}"
        candidates = []
        for pid, _ in pairs:
            _, detail = local_http("http://127.0.0.1:18083/api/v1/products/" + pid)
            sku = detail["data"]
            doc = local_es("GET", f"/{index}/_doc/{pid}")["_source"]
            if sku["id"] != pid or doc["productId"] != pid or sku["productName"] != doc["productName"] or (
                    sku["categoryName"] != doc["productCategoryName"] or
                    sku["productStatus"] != doc["status"] or doc["status"] not in ACTIVE):
                raise ValueError("Evaluation SKU no longer matches its shopping detail")
            candidates.append({"productId": pid, "rawName": doc["productName"], "category": doc["productCategoryName"]})
        group_inputs.append({"ingredientId": group_id, "searchTerm": term, "candidates": candidates})
        expected[group_id] = expected_cards(term, pairs, False)
    folder.mkdir(exist_ok=True, parents=True)
    if case_set == FISH_CASES:
        source = local_es("GET", f"/recipe/_doc/{FISH_RECIPE_ID}")["_source"]
        if source["title"] != "갈치생강구이" or "생강 1톨" not in source["ingredientsText"] or not source["steps"] or not all(source["steps"]):
            raise ValueError("The recipe or its ginger ingredient changed")
        write(folder / "card-recipe.json", {key: source[key] for key in ("recipeId", "title", "ingredientsText", "steps")})
    write(folder / "card-candidates.json", group_inputs)
    write(folder / "card-expected.json", expected)


# 지정한 JAR의 클래스와 라이브러리로 측정기를 컴파일하고 클래스 경로와 JAR 해시를 제공한다.
@contextmanager
def compiled_purchase_probe(jar):
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        with jar.open("rb") as binary:
            artifact = hashlib.sha256()
            for chunk in iter(lambda: binary.read(1024 * 1024), b""):
                artifact.update(chunk)
            binary.seek(0)
            with ZipFile(binary) as archive:
                for name in archive.namelist():
                    if name.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")):
                        archive.extract(name, root)
        classpath = f"{root}/BOOT-INF/classes:{root}/BOOT-INF/lib/*:{root}"
        subprocess.run(["javac", "-proc:none", "-cp", classpath, "-d", tmp,
                        str(Path(__file__).with_name("PurchaseCardProbe.java"))], check=True)
        yield classpath, artifact.hexdigest()


# 고정된 구매 후보 또는 실제 검색 후보로 JAR의 판정을 반복 실행해 기대 상품 ID와 대조한다.
def probe_cards(folder, jar, repeats, retrieved, case_set, ready_only):
    fixture = folder / "card-candidates.json"
    labels = read(folder / "card-expected.json")
    inputs = read(fixture)
    recipe = read(folder / "card-recipe.json") if case_set == FISH_CASES else {}
    expected = {term: expected_cards(term, pairs, False) for term, pairs in case_set.items()}
    if (len(inputs) != len(case_set) or {g["searchTerm"] for g in inputs} != set(case_set)
            or len(labels) != len(case_set) or {g["ingredientId"] for g in inputs} != set(labels)):
        raise ValueError("Frozen fixture is missing or duplicating evaluation groups")
    for group in inputs:
        key, term = group["ingredientId"], group["searchTerm"]
        if expected[term] != labels[key] or {p["productId"] for p in group["candidates"]} != {
                pid for pid, _ in case_set[term]}:
            raise ValueError("Frozen candidates and labels diverged")
    messages = ["메추리알은 손질 없이 바로 쓸 수 있게 이미 껍질을 벗긴 상품만 보여줘."] if ready_only else []
    suffix = "-ready" if ready_only else ""
    labels = {g["ingredientId"]: expected_cards(g["searchTerm"], case_set[g["searchTerm"]], ready_only) for g in inputs}
    with compiled_purchase_probe(jar) as (classpath, artifact_hash):
        # Use application classes and dependency versions from the supplied artifact.
        if retrieved:
            command = ["java", "-cp", classpath, "com.barofarm.ai.config.PurchaseCardProbe", str(fixture), "queries"]
            queries = json.loads(subprocess.run(command, text=True, capture_output=True, check=True).stdout.splitlines()[-1])
            labels = {}
            for group in inputs:
                key, term = group["ingredientId"], group["searchTerm"]
                hits = local_es("POST", "/product/_search", queries[key])["hits"]["hits"]
                if set(RETRIEVED_LABELS[term]) != {h["_id"] for h in hits}:
                    raise ValueError("Review the changed ES candidates before scoring: " + term)
                group["candidates"] = [{"productId": h["_id"], "rawName": h["_source"]["productName"],
                                        "category": h["_source"]["productCategoryName"]} for h in hits]
                labels[key] = expected_cards(term, RETRIEVED_LABELS[term].items(), ready_only)
            fixture = folder / "retrieved-candidates.json"
            write(fixture, inputs)
        raw_search = {g["ingredientId"]: [{"productId": p["productId"]}
                                          for p in g["candidates"]] for g in inputs}
        # The service sends only nonempty groups to the model. Empty results are known from search.
        active = [group for group in inputs if group["candidates"]]
        active_ids = {group["ingredientId"] for group in active}
        prefix = "retrieved" if retrieved else "fixed"
        fixture = folder / f"{prefix}{suffix}-model-input.json"
        write(fixture, active)
        write(folder / f"{prefix}{suffix}-expected.json", labels)
        no_model = card_metrics(labels, raw_search)
        server_started = perf_counter()
        server = server_only_cards(inputs, {"깐메추리알"} if ready_only else set())
        server_ms = (perf_counter() - server_started) * 1000
        server_metrics = card_metrics(labels, server)
        inputs_hash = hashlib.sha256(fixture.read_bytes()).hexdigest()
        trace = folder / f"{prefix}{suffix}-card-probe.jsonl"
        with trace.open("x") as out:
            for run in range(repeats):
                command = ["java", "-cp", classpath, "com.barofarm.ai.config.PurchaseCardProbe",
                           str(fixture), json.dumps(messages, ensure_ascii=False), json.dumps(recipe.get("steps", []), ensure_ascii=False)]
                call = subprocess.run(command, text=True, capture_output=True, check=True)
                observation = json.loads(next(line.removeprefix("CARD_OBSERVATION ") for line in call.stdout.splitlines()
                                              if line.startswith("CARD_OBSERVATION ")))
                selected = observation["selected"]
                complete = observation["allGroupsObserved"] and set(selected) == active_ids
                observation.update(run=run + 1, jarSha256=artifact_hash, inputsSha256=inputs_hash,
                                   policy="preparable-products", rawCandidateMetrics=no_model, sourceRecipe=recipe,
                                   serverOnly=server, serverMetrics=server_metrics, serverMs=server_ms,
                                   candidateTrace=purchase_trace(inputs, observation))
                observation["metrics"] = card_metrics(labels, {key: selected.get(key, []) for key in labels}) if complete else None
                failures = re.findall(r"category=([\w.]+)", call.stdout + call.stderr)
                observation["modelFailures"] = failures
                usage = re.search(r"promptTokens=(\d+) completionTokens=(\d+) totalTokens=(\d+)", call.stdout)
                observation["tokens"] = list(map(int, usage.groups())) if usage else None
                out.write(json.dumps(observation, ensure_ascii=False) + "\n")
                out.flush()
                print(prefix, run + 1, observation["elapsedMs"], observation["metrics"], failures, flush=True)
                if any("exhausted" in reason or "429" in reason for reason in failures):
                    raise SystemExit("Rate limit observed; remaining calls skipped")
                if run < repeats - 1:
                    sleep(15)


# 손질 가능한 원물과 반드시 손질된 상품을 사야 하는 요청을 고정 시나리오로 비교한다.
def check_preparable_products(folder, jar):
    eggs = [("e1", "껍질째 생메추리알 20구"), ("e2", "삶아서 깐 메추리알 300g")]
    garlic = [("g1", "통마늘 300g"), ("g2", "다진 마늘 200g")]
    scenarios = [
        ("양배추", "잎을 한 장씩 떼어 속을 싸서 찐다.", [], [("c1", "통양배추"), ("c2", "채 썬 양배추")], {"c1"}),
        ("깐 메추리알", "메추리알을 삶아 껍질을 벗기고 조린다.", [], eggs[:1], {"e1"}),
        ("깐 메추리알", "메추리알을 조린다.", ["메추리알은 이미 깐 것만"], eggs, {"e2"}),
        ("다진 마늘", "다진 마늘을 넣어 볶는다.", [], garlic, {"g1", "g2"}),
        ("다진 마늘", "다진 마늘을 넣어 볶는다.", ["마늘은 다져진 것만"], garlic, {"g2"}),
        ("마늘", "마늘을 다져 넣는다.", [], [("s1", "마늘맛 소스")], set()),
    ]
    folder.mkdir(parents=True, exist_ok=True)
    requests = []
    for term, step, messages, items, _ in scenarios:
        candidates = [{"productId": pid, "rawName": name, "category": "식품"} for pid, name in items]
        group = {"ingredientId": "m1", "searchTerm": term, "candidates": candidates}
        requests.append({"groups": [group], "messages": messages, "steps": [step]})
    fixture = folder / "requests.json"
    write(fixture, requests)
    passed = True
    with compiled_purchase_probe(jar) as (classpath, artifact_hash):
        call = subprocess.run(["java", "-cp", classpath, "com.barofarm.ai.config.PurchaseCardProbe",
                               str(fixture), "series"], capture_output=True, text=True, check=True)
        rows = []
        failures = []
        for line in call.stdout.splitlines():
            if line.startswith("CARD_OBSERVATION "):
                row = json.loads(line.removeprefix("CARD_OBSERVATION "))
                row["modelFailures"] = failures
                rows.append(row)
                failures = []
            else:
                failures.extend(re.findall(r"category=([\w.]+)", line))
        for number, (scenario, row) in enumerate(zip(scenarios, rows, strict=True), 1):
            term, step, _, _, expected = scenario
            selected = {card["productId"] for card in row["selected"].get("m1", [])}
            row.update(jarSha256=artifact_hash, expected=sorted(expected), recipeStep=step,
                       candidateTrace=purchase_trace(requests[number - 1]["groups"], row),
                       passed=row["allGroupsObserved"] and selected == expected)
            write(folder / f"result-{number}.json", row)
            outcome = sorted(selected) if row["allGroupsObserved"] else "NO_VALID_RESPONSE"
            print(number, term, sorted(expected), outcome, row["passed"], row["modelFailures"], flush=True)
            passed = passed and row["passed"]
    if not passed:
        raise SystemExit("고정 후보 평가 미통과. 각 결과의 modelFailures와 선택 ID를 확인하세요.")



# 장바구니 재료가 재료표에 나오고 제외 재료가 재료표·단계에 없는 원문 ID를 기준 답으로 삼는다.
def acceptable(docs, included, excluded, aliases):
    # Strict reference criterion: at least one named basket food in the ingredient
    # list; for explicit exclusions, inspect the original ingredients AND steps.
    banned = terms(excluded, aliases)
    wanted = terms(included, aliases) - banned
    return sorted(key for key, doc in docs.items()
                  if any(t in doc["ingredientsText"] for t in wanted)
                  and not any(t in "\n".join([doc["ingredientsText"], *doc["steps"]]) for t in banned))


# 문서 키를 정렬한 뒤 본문 전체를 해시해 재실행 때 같은 원문인지 확인한다.
def document_hash(docs):
    originals = {rid: original_recipe(doc) for rid, doc in docs.items()}
    content = json.dumps(originals, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
    return hashlib.sha256(content).hexdigest()


# 기존 골든셋의 품목을 읽어 새 평가용 장바구니와 겹치는지 확인할 때 쓴다.
def previous_basket_foods():
    path = ROOT / "scripts/goldenset/run_goldenset.py"
    for node in ast.parse(path.read_text()).body:
        if isinstance(node, ast.Assign) and any(isinstance(t, ast.Name) and t.id == "SCENARIOS" for t in node.targets):
            return {food for _, cart, _ in ast.literal_eval(node.value) for food in cart}
    raise ValueError("Could not identify previous development baskets")


# 개발·평가 품목이 겹치지 않는지 확인하고 장바구니, 기준 답, 재현용 해시를 함께 고정한다.
def freeze(folder, definition):
    config = read(definition)
    # 1. 개발·평가용 품목이 겹치지 않는지 확인하고 레시피 색인을 원본과 대조한다.
    cases_by_split, aliases = config["cases"], config.get("aliases", {})
    if set(cases_by_split) != {"dev", "holdout"} or not all(cases_by_split.values()):
        raise ValueError("Expected non-empty development and held-out splits")
    if folder.exists():
        raise SystemExit("Frozen set already exists. Replay it or pass a fresh --dir.")
    recipe_index, product_index = index_for("recipe"), index_for("product")
    docs = documents(recipe_index)
    check_originals(docs)
    pilot = read(ROOT / "docs/audits/cart-recipe/public-source-pilot-20261128.json")
    prior_groups = {r["listed_item"] for r in pilot["wholesale"]["examples"]}
    groups = {split: {x for basket, _ in cases for x in basket} for split, cases in cases_by_split.items()}
    if terms(groups["dev"] | prior_groups | previous_basket_foods(), aliases) & terms(groups["holdout"], aliases):
        raise ValueError("Evaluation and development share a commodity group")
    baskets, labels = [], {}
    catalog = catalog_reference()
    # 2. 장바구니 입력을 만들고 각 발화 조건에 맞는 원문 ID를 정답으로 기록한다.
    for split, cases in cases_by_split.items():
        for ordinal, (items, excluded_item) in enumerate(cases, start=1):
            case_id = f"{split}-{ordinal:02}"
            prod = [select_product(product_index, item, catalog) for item in items]
            turns = [{"messages": [], "excluded": []}]
            if excluded_item:
                turns.append({"messages": [f"{excluded_item} 없이 다른 요리로 추천해 줘"],
                              "excluded": [excluded_item]})
            baskets.append({"caseId": case_id, "split": split, "products": prod, "turns": turns})
            labels[case_id] = [acceptable(docs, items, turn["excluded"], aliases) for turn in turns]
    folder.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=folder.parent) as tmp:
        # 3. 입력·정답과 검증용 해시를 임시 폴더에 모두 쓴 뒤 완성된 평가 세트를 공개한다.
        staging = Path(tmp) / "frozen"
        staging.mkdir()
        write(staging / "inputs.json", baskets)
        write(staging / "labels.json", labels)
        write(staging / "manifest.json", {"recipeIndex": recipe_index, "productIndex": product_index,
              "sourceDocumentsChecked": len(docs), "recipeContentHash": document_hash(docs), "splitGroups": {k: len(v) for k, v in groups.items()},
              "artifacts": {n: hashlib.sha256((staging / n).read_bytes()).hexdigest()
                            for n in ["inputs.json", "labels.json"]},
              "criterion": "Original ingredient mention and explicit exclusion in ingredients plus steps; "
                           "lexical reference, not an independent human judgement of cooking feasibility."})
        staging.rename(folder)
    print(json.dumps(read(folder / "manifest.json"), ensure_ascii=False))


# 입력·판정표 해시와 원문 내용을 검사한 뒤 메타데이터, 장바구니 입력, 기준 답을 반환한다.
def load_set(folder, recipe_index=None):
    manifest = read(folder / "manifest.json")
    for name, expected in manifest["artifacts"].items():
        if hashlib.sha256((folder / name).read_bytes()).hexdigest() != expected:
            raise ValueError("Frozen evaluation files changed")
    # 매핑만 바뀐 재색인은 허용한다. 원문 ID와 본문까지 같아야 동결한 정답을 비교할 수 있다.
    manifest["evaluatedIndex"] = recipe_index or index_for("recipe")
    if document_hash(documents(manifest["evaluatedIndex"])) != manifest["recipeContentHash"]:
        raise ValueError("Recipe documents changed after labels were frozen")
    return manifest, read(folder / "inputs.json"), read(folder / "labels.json")


# 보유 재료 일치와 제외 재료 조건을 담은 원문 검색 평가용 Elasticsearch 질의를 만든다.
def source_query(keywords, excluded, excluded_recipe_id=None):
    # 1. 실제 장바구니 재료만 남긴다. 집에 있는 재료는 이 검색어 목록에 합치지 않는다.
    banned = sorted({x.strip() for x in excluded if x and x.strip()})
    remaining = sorted({x.strip() for x in keywords if x and x.strip()} - set(banned))
    if not remaining:
        return None

    # 2. 원문 재료표에 있는 재료마다 1점을 준다. 제목과 반복 횟수는 순위에 영향을 주지 않는다.
    ranked = [{"constant_score": {"filter": {"term": {"ingredientKeys": term}}}} for term in remaining]
    excluded_source = [{"term": {field: term}} for term in banned for field in ("ingredientKeys", "stepIngredientKeys")]
    if excluded_recipe_id:
        excluded_source.append({"term": {"recipeId": excluded_recipe_id}})
    return {"bool": {"should": ranked, "minimum_should_match": 1, "must_not": excluded_source}}


# 지정한 인덱스에서 평가 질의를 실행하고 검색 순서대로 원문 ID를 반환한다.
def search(index, keywords, excluded, excluded_recipe_id=None):
    query = source_query(keywords, excluded, excluded_recipe_id)
    if query is None:
        return []
    body = {"size": 3, "_source": False, "sort": [{"_score": "desc"}, {"recipeId": "asc"}], "query": query}
    return [h["_id"] for h in local_es("POST", "/" + index + "/_search", body)["hits"]["hits"]]


def require_keyword_fields(index, *fields):
    properties = local_es("GET", f"/{index}/_mapping")[index]["mappings"]["properties"]
    if not all(properties.get(field, {}).get("type") == "keyword" and properties[field].get("index", True)
               for field in fields):
        raise ValueError(f"{index} needs indexed keyword fields {fields} for exact retrieval")


def basket_ingredients(product_index, products):
    """Read the same stored SKU names as the endpoint. Source commodity labels never enter retrieval."""
    fields = ["productId", "productName", "normalizedIngredientName", "status", "price"]
    hits = local_es("POST", f"/{product_index}/_mget", {
        "docs": [{"_id": product["productId"], "_source": fields} for product in products]})["docs"]
    names = []
    for hit in hits:
        if hit.get("found"):
            doc = hit["_source"]
            price = doc.get("price")
            if (doc.get("productId") == hit["_id"] and doc.get("status") in ACTIVE
                    and (doc.get("productName") or "").strip() and price is not None and price >= 0
                    and (doc.get("normalizedIngredientName") or "").strip()):
                names.append(doc["normalizedIngredientName"])
    return names


# 동결한 장바구니로 검색을 반복해 상위 후보와 기준 원문이 겹치는지 측정한다.
def retrieval(folder, repeats, recipe_index=None):
    manifest, inputs, labels = load_set(folder, recipe_index)
    index = manifest["evaluatedIndex"]
    product_index = manifest["productIndex"]
    require_keyword_fields(index, "ingredientKeys", "stepIngredientKeys")
    require_keyword_fields(product_index, "normalizedIngredientName")
    rows, counts = [], {}
    for case in inputs:
        names = basket_ingredients(product_index, case["products"])
        for turn_no, turn in enumerate(case["turns"], 1):
            acceptable_ids = set(labels[case["caseId"]][turn_no - 1])
            arm = "indexed_ingredient_exact"
            queries_es = source_query(names, turn["excluded"]) is not None
            runs = []
            for run in range(1, repeats + 1):
                start = perf_counter()
                result = search(index, names, turn["excluded"])
                elapsed = (perf_counter() - start) * 1000
                runs.append(result)
                rows.append({"caseId": case["caseId"], "turn": turn_no, "run": run, "arm": arm,
                             "elapsedMs": round(elapsed, 3) if queries_es else None,
                             "cartIngredientNames": names, "queriedEs": queries_es, "candidateIds": result})
            k = (case["split"], arm)
            group = counts.setdefault(k, {"withAnswer": 0, "hitAt3": 0, "withoutAnswer": 0,
                                          "emptyForNoAnswer": 0, "unstableTurns": 0, "suggested": 0,
                                          "outsideReference": 0, "turnsWithoutEligibleCartKey": 0, "latencies": []})
            group["suggested"] += len(runs[0])
            group["outsideReference"] += len(set(runs[0]) - acceptable_ids)
            group["unstableTurns"] += any(x != runs[0] for x in runs[1:])
            group["turnsWithoutEligibleCartKey"] += not queries_es
            if queries_es:
                group["latencies"].extend(row["elapsedMs"] for row in rows[-repeats:])
            if acceptable_ids:
                group["withAnswer"] += 1
                group["hitAt3"] += bool(acceptable_ids.intersection(runs[0]))
            else:
                group["withoutAnswer"] += 1
                group["emptyForNoAnswer"] += not runs[0]
    output = {}
    for (split, arm), g in counts.items():
        measured = g.pop("latencies")
        g["medianEsMs"] = round(median(measured), 3) if measured else None
        output.setdefault(split, {})[arm] = g
    output["recipeIndex"] = index
    output["recipeContentHash"] = manifest["recipeContentHash"]
    output["scope"] = "Retrieval only. No previous recipe selection. Frozen reference IDs use original text."
    output["productIndex"] = product_index
    write(folder / "retrieval-exact-runs.json", rows)
    write(folder / "retrieval-exact-summary.json", output)
    print(json.dumps(output, ensure_ascii=False))


def check_cart_rules(folder, recipe_index):
    """Check disclosed development examples separately from frozen evaluation baskets."""
    manifest, _, _ = load_set(folder, recipe_index)
    index = manifest["evaluatedIndex"]
    docs = documents(index)
    # 1. 실제 판매 상품을 장바구니로 본다. 집에 있는 두부는 사용자 발화로만 주어진다.
    catalog = catalog_reference()
    products = {food: select_product(manifest["productIndex"], food, catalog, required_key=food)
                for food in ["양파", "감자"]}
    require_keyword_fields(index, "ingredientKeys", "stepIngredientKeys")
    require_keyword_fields(manifest["productIndex"], "normalizedIngredientName")
    if any(doc.get("normalizedIngredientName") != food for food, doc in products.items()):
        raise ValueError("Cart rule fixtures need products with verified onion and potato keys")
    onion_only = search(index, [products["양파"]["normalizedIngredientName"]], ["양파"])
    potato = search(index, [p["normalizedIngredientName"] for p in products.values()], ["양파"])
    allowed = {rid for rid, doc in docs.items() if "감자" in doc["ingredientKeys"]
               and "양파" not in set(doc["ingredientKeys"] + doc["stepIngredientKeys"])}
    tofu_control = search(index, ["두부"], ["양파"])
    if onion_only or not tofu_control or not potato or not set(potato).issubset(allowed):
        raise ValueError("A household-only or forbidden ingredient could qualify a recipe")

    # 2. 순위와 분리해 단계 제외를 검증한다. 오이 개발 예시 중 원문 단계에만 양파가 나오는 실제 ID를 쓴다.
    step_only = [rid for rid, doc in docs.items() if "오이" in doc["ingredientKeys"]
                 and "양파" not in doc["ingredientKeys"] and "양파" in doc["stepIngredientKeys"]]
    checked = []
    for rid in step_only:
        path = f"/{index}/_explain/{rid}"
        before = local_es("POST", path, {"query": source_query(["오이"], [])})["matched"]
        after = local_es("POST", path, {"query": source_query(["오이"], ["양파"])})["matched"]
        if after:
            raise ValueError("A step-only forbidden ingredient passed the filter")
        if before:
            checked.append(rid)
    if not checked:
        raise ValueError("No real source proved the step-only exclusion")
    result = {"sourceIndex": index, "recipeContentHash": manifest["recipeContentHash"],
              "frozenSetHashes": manifest["artifacts"], "cartProductIds": [p["productId"] for p in products.values()],
              "onlyCartOnionExcludedWithHouseholdTofu": onion_only, "householdTofuSearchControl": tofu_control,
              "potatoAndOnionWithOnionExcluded": potato, "eligibleOriginals": len(allowed),
              "cucumberSourcesRejectedOnlyAfterStepExclusion": checked,
              "scope": "Search only; household and cart inputs already separated. No model or chat was called."}
    write(folder / "cart-anchor-exact-regression.json", result)
    print(json.dumps(result, ensure_ascii=False))


# 로컬 서비스에 JSON 요청을 보내고 HTTP 상태와 본문을 돌려준다. owner가 있으면 사용자 헤더를 넣는다.
def local_http(url, method="GET", owner=None, payload=None):
    headers = {"Content-Type": "application/json"}
    if owner:
        headers["X-User-Id"] = str(owner)
    request = Request(url, method=method, headers=headers,
                      data=None if payload is None else json.dumps(payload).encode())
    with urlopen(request, timeout=60) as response:
        return response.status, json.load(response)


@contextmanager
def actual_shopping_cart(products):
    """Create a disposable shopping basket using only verified real source items."""
    buyer = uuid4()
    base = "http://127.0.0.1:18083/api/v1"
    # 평가용 장바구니 준비와 정리에 필요한 SQL을 로컬 쇼핑 DB에 실행한다.
    def shopping_sql(unquoted_sql):
        # 비밀번호는 로컬 컨테이너 안에서만 참조한다. 인자·결과·추적 파일에는 넣지 않는다.
        return subprocess.run(
            ["docker", "exec", "-i", "baro-shopping-recipe-mysql", "sh", "-c",
             'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql --user="$MYSQL_USER" -BN baro_shopping'],
            input=unquoted_sql, text=True, capture_output=True, check=True).stdout.strip()
    owner_key = f"buyer_id=X'{buyer.hex}'"
    if shopping_sql(f"SELECT COUNT(*) FROM cart WHERE {owner_key}") != "0":
        raise ValueError("Temporary cart owner already exists")
    try:
        for product in products:
            _, response = local_http(base + "/products/" + product["productId"])
            detail = response["data"]
            option = next(o for o in detail["inventoryOptions"] if o["quantity"] > 0)
            if detail["productName"] != product["productName"]:
                raise ValueError("Frozen title no longer matches the real catalog")
            local_http(base + "/carts/items", "POST", buyer, {
                "productId": detail["id"], "quantity": 1, "unitPrice": detail["price"],
                "inventoryId": option["inventoryId"]})
        _, response = local_http(base + "/carts", owner=buyer)
        actual = {p["productId"]: p["productName"] for p in response["data"]["items"]}
        if actual != {p["productId"]: p["productName"] for p in products}:
            raise ValueError("Live shopping cart diverged from the frozen evaluation input")
        yield buyer
    finally:
        # 삭제 범위는 이번 실행 직전 비어 있음을 확인한 UUID 하나다. 앱은 항목만 지워 빈 cart 행도 정리한다.
        if shopping_sql(f"SELECT COUNT(*) FROM cart WHERE {owner_key}") != "0":
            local_http(base + "/carts", "DELETE", buyer)
            shopping_sql(f"DELETE FROM cart WHERE {owner_key} AND NOT EXISTS "
                         "(SELECT 1 FROM cart_item WHERE cart_item.cart_id=cart.id)")
            if shopping_sql(f"SELECT COUNT(*) FROM cart WHERE {owner_key}") != "0":
                raise ValueError("Temporary evaluation cart cleanup failed")


# 장바구니·발화 차례·반복 번호를 조합해 두 추천 방식에 공통으로 사용할 요청 목록을 만든다.
def expected_requests(cases, repeats, source_hash):
    return [{"caseId":case["caseId"], "turn":turn_no, "run":run, "products":case["products"],
             "messages":turn["messages"], "inputSha256":source_hash}
            for case in cases for turn_no,turn in enumerate(case["turns"],1) for run in range(1,repeats+1)]


# 동결된 평가 입력을 구버전 GET API로 재생한다. 후속 발화는 지원하지 않은 요청으로 기록한다.
def collect_baseline(folder, repeats, api_port):
    manifest, inputs, _ = load_set(folder)
    cases = [case for case in inputs if case["split"] == "holdout"]
    source_hash = manifest["artifacts"]["inputs.json"]
    plan_path = folder / "frozen-holdout-requests.jsonl"
    requests = expected_requests(cases, repeats, source_hash)
    plan_content = "".join(json.dumps(r,ensure_ascii=False)+"\n" for r in requests)
    if plan_path.exists() and plan_path.read_text()!=plan_content:
        raise ValueError("Refusing to change the matched evaluation requests")
    if not plan_path.exists():
        plan_path.write_text(plan_content)
    path = folder / "baseline-endpoint.jsonl"
    reasons, times = Counter(), []
    with path.open("x") as out:
        for case in cases:
            with actual_shopping_cart(case["products"]) as buyer:
                for request in (r for r in requests if r["caseId"] == case["caseId"]):
                    row = {k:request[k] for k in ("caseId","turn","run","inputSha256")}
                    row.update(arm="baseline", elapsedMs=None, recipeName=None, response=None, httpStatus=None,
                               inputTokens=None, outputTokens=None, costUsd=None, modelCalls=None)
                    if request["messages"]:
                        # 기존 GET은 메시지를 받을 수 없다. 빈 조건으로 다시 호출하면 비교 입력이 달라진다.
                        row.update(reason="UNSUPPORTED_CONVERSATION", httpAttempted=False)
                    else:
                        start=perf_counter()
                        try:
                            status, envelope = local_http(
                                f"http://127.0.0.1:{api_port}/api/v1/recommendations/recipes/" + str(buyer), owner=buyer)
                            result=envelope["data"]
                            if "source" in result or "evidenceSteps" in result:
                                raise ValueError("Expected a running legacy GET, received RAG response")
                            row.update(reason=result["reason"], httpStatus=status, response=envelope,
                                       recipeName=result.get("recipeName"))
                        except HTTPError as error:
                            row.update(reason="HTTP_ERROR", httpStatus=error.code,
                                       response=error.read(12000).decode(errors="replace"))
                        row.update(httpAttempted=True, elapsedMs=round((perf_counter()-start)*1000,3))
                        if row["reason"]=="INGREDIENTS_NOT_INDEXED":
                            row.update(inputTokens=0,outputTokens=0,costUsd=0,modelCalls=0,
                                       usageBasis="Legacy service returned before model invocation")
                        times.append(row["elapsedMs"])
                    out.write(json.dumps(row,ensure_ascii=False)+"\n")
                    out.flush()
                    reasons[row["reason"]]+=1
    report={"split":"holdout","inputSha256":source_hash,"matchedRequestRows":len(requests),
            "actualLegacyGetCalls":len(times),"medianLegacyGetMs":median(times),
            "reasons":dict(reasons),"productAndRecipeIndexesUnmodified":True}
    write(folder / "baseline-endpoint-summary.json", report)
    print(json.dumps(report))


# 이미 고정한 요청 JSONL을 읽어 사례와 실행 순서를 복원한다.
def read_case_plan(folder):
    plan_path = folder / "frozen-holdout-requests.jsonl"
    return [json.loads(line) for line in plan_path.read_text().splitlines()]


def capture_rag(folder, api_port, logfile, repeats, interval_seconds=15, case_id=None):
    """Replay the same held-out inputs with an isolated evaluation app's per-call debug log."""
    manifest, inputs, _ = load_set(folder)
    plan = read_case_plan(folder)
    cases = [case for case in inputs if case["split"] == "holdout"]
    if plan != expected_requests(cases, repeats, manifest["artifacts"]["inputs.json"]):
        raise ValueError("Requests do not identify the frozen inputs")
    if case_id:
        cases = [c for c in cases if c["caseId"] == case_id]
        plan = [r for r in plan if r["caseId"] == case_id]
        if not cases:
            raise ValueError("Case absent from frozen holdout")
    path = folder / "rag-endpoint.jsonl"
    if not logfile.is_file():
        raise ValueError("Expected an existing dedicated app log for sequential measurements")
    saved = [json.loads(l) for l in path.read_text().splitlines()] if path.exists() else []
    if len(saved)>len(plan) or any(any(r.get(k) != req[k] for k in ("caseId","turn","run","inputSha256"))
                                  for r,req in zip(saved,plan)):
        raise ValueError("Saved trace is not a prefix of the frozen requests")
    finished = {(r["caseId"],r["turn"],r["run"]):r for r in saved}
    with path.open("a") as out, logfile.open() as app_log:
        for case in cases:
            case_plan=[r for r in plan if r["caseId"]==case["caseId"]]
            if all((r["caseId"],r["turn"],r["run"]) in finished for r in case_plan):
                continue
            current_by_run = {}
            with actual_shopping_cart(case["products"]) as buyer:
                for request in case_plan:
                    run = request["run"]
                    key=(request["caseId"], request["turn"], run)
                    if key in finished:
                        if finished[key].get("selectedId"):
                            current_by_run[run] = finished[key]["selectedId"]
                        continue
                    url = f"http://127.0.0.1:{api_port}/api/v1/recommendations/recipes/{buyer}"
                    messages = request["messages"]
                    payload = {"messages": messages, "currentRecipeId": current_by_run.get(run)} if messages else None
                    app_log.seek(0,2)
                    started = perf_counter()
                    try:
                        status, wire = local_http(url+"/chat" if messages else url,
                                                  "POST" if messages else "GET", buyer, payload)
                        data = wire["data"]
                        if "evidenceSteps" not in data:
                            raise ValueError("Expected RAG response with explicit evidenceSteps")
                    except HTTPError as error:
                        status,wire,data = error.code,error.read(12000).decode(errors="replace"),{}
                    elapsed = (perf_counter()-started)*1000
                    # 전용 로그 수집기가 직전 요청의 마지막 줄을 기록할 여유를 준다. 이 대기 시간은 HTTP 측정에서 빠진다.
                    sleep(0.15)
                    lines = app_log.read().splitlines()
                    searches = [m.group(1) for line in lines if (m:=re.search(r"recipe\.search candidates=\[([^\]]*)\]",line))]
                    if len(searches)>1:
                        raise ValueError("Multiple searches in a single request; cannot correlate this log")
                    candidates = [s.strip() for s in searches[0].split(",") if s.strip()] if searches else None
                    if candidates is None and data.get("reason") == "NO_IDENTIFIED_INGREDIENT":
                        candidates=[]
                    stages = []
                    for line in lines:
                        if "recipe.model " in line:
                            stages.append(dict(re.findall(r"(\w+)=([^\s,]+)",line.split("recipe.model ",1)[1])))
                    search_ms = [int(m.group(1)) for line in lines if "recipe.search " in line
                                 and (m:=re.search(r"elapsedMs=(\d+)",line))]
                    failed_types = {m.group(1) for line in lines
                                    if (m:=re.search(r"LLM 호출 실패 \((\w+)\)",line))}
                    failures = [{"type":m.group(1),"category":m.group(2),"elapsedMs":int(m.group(3))}
                                for line in lines if (m:=re.search(r"LLM 호출 실패 \((\w+)\) category=([\w.]+) elapsedMs=(\d+)",line))]
                    error_text = "\n".join(lines).lower()
                    diagnostics = [code for code,marker in (("TIMEOUT","timeout"),("DEADLINE","deadline exceeded"),
                        ("RATE_LIMIT","resource_exhausted"),("RATE_LIMIT_429","429 too many"),
                        ("BAD_SCHEMA","invalid_argument"),("PARSE","jsonprocessingexception")) if marker in error_text]
                    observed_model_types = {st.get("type") for st in stages}
                    # 모델 호출 로그의 토큰 기록을 합산할 때 관측되지 않은 값을 구분한다.
                    def token_count(field):
                        if stages and not (failed_types-observed_model_types) and all(str(stage.get(field,"")).isdigit() for stage in stages):
                            return sum(int(stage[field]) for stage in stages)
                        return None
                    selected=(data.get("source") or {}).get("recipeId")
                    if selected:
                        current_by_run[run]=selected
                    shopping_terms = {m["sourceText"]:m["searchTerm"] for m in data.get("ingredientMatches",[])
                                      if m["state"] == "NOT_FOUND_IN_CART"}
                    cards = []
                    for group in data.get("missingRecommendations", []):
                        source_text = group["ingredientName"]
                        ref = {"sourceText": source_text, "ingredient": shopping_terms.get(source_text, "")}
                        cards.extend({**ref, "productId": p["productId"]} for p in group["products"])
                    row={k:request[k] for k in ("caseId","turn","run","inputSha256")}
                    row.update(arm="rag",reason=data.get("reason","HTTP_ERROR"),recipeName=data.get("recipeName"),
                               httpStatus=status,recipeIndex=manifest["evaluatedIndex"],candidateIds=candidates,
                               selectedId=selected,response=wire,evidenceSteps=data.get("evidenceSteps",[]),
                               cards=cards,elapsedMs=round(elapsed,3),inputTokens=token_count("promptTokens"),
                               outputTokens=token_count("completionTokens"),totalTokens=token_count("totalTokens"),
                               stages=stages,searchElapsedMs=search_ms[0] if search_ms else None,
                               failedModelTypes=sorted(failed_types),modelFailures=failures,diagnostics=diagnostics,
                               recordedAtUtc=datetime.now(timezone.utc).isoformat(),
                               modelCallsObserved=len(observed_model_types|failed_types),costUsd=None)
                    out.write(json.dumps(row,ensure_ascii=False)+"\n")
                    out.flush()
                    finished[key]=row
                    categories={f["category"] for f in failures}
                    if "resource_exhausted_daily" in categories:
                        raise SystemExit("Provider daily limit observed. Saved trace; no retry. Reset time not supplied.")
                    if categories.intersection({"resource_exhausted_minute","resource_exhausted","provider_429"}):
                        raise SystemExit("Provider rate limit observed. Saved trace; no new external calls.")
                    if len(finished)<len(plan):
                        sleep(interval_seconds)
    print(json.dumps({"matchedRequests":len(plan),"trace":path.name}))


def endpoint_summary(rows, repeats):
    """Summarize all observed runs; leave missing operations and reviews unmeasured."""
    split_groups = defaultdict(list)
    for row in rows:
        split_groups[(row["split"], row["arm"])].append(row)
    report = {}
    for (split, arm), group in split_groups.items():
        review = [r["review"] for r in group if r["review"] is not None]
        decisions = defaultdict(list)
        for row in group:
            if row["reason"] == "UNSUPPORTED_CONVERSATION":
                continue
            name = row.get("selectedId") if arm == "rag" else row["recipeName"]
            if name or row["reason"] != "OK":
                decisions[(row["caseId"], row["turn"])].append((name, row["reason"]))
        complete = [v for v in decisions.values() if len(v) == repeats]
        costs = [r["costUsd"] for r in group if r["costUsd"] is not None]
        times = [r["elapsedMs"] for r in group if r["elapsedMs"] is not None]
        metrics = {"observed": len(group), "attemptsWithLatency": len(times), "medianElapsedMs": median(times) if times else None,
                   "costObserved": len(costs), "totalObservedCostUsd": sum(costs) if costs else None,
                   "humanReviewed": len(review), "usedBasketAndMetConditions":
                       sum(r["usesBasket"] and r["meetsConditions"] for r in review) if review else None,
                   "turnsWithAllDecisions": len(complete), "changedDecisions":
                       sum(len(set(v)) > 1 for v in complete) if complete else None}
        if arm == "rag":
            metrics.update(
                knownAnswerRuns=sum(bool(r["hasReference"]) for r in group),
                eligibleSelections=sum(r["hasReference"] and r["suitableSelection"] is True for r in group),
                noAnswerRuns=sum(not r["hasReference"] for r in group),
                correctNoAnswerRuns=sum(not r["hasReference"] and r["suitableSelection"] is True for r in group),
                unavailableRetrievalTrace=sum(not r["retrievalObserved"] for r in group),
                alternativeRequestsWithPreviousId=sum(bool(r["previousIdForDifferentRequest"]) for r in group),
                repeatedPreviousRecipe=sum(r["repeatedPreviousRecipe"] for r in group),
                candidatesOutsideReference=sum(len(r["outsideReferenceIds"]) for r in group),
                retrievalHits=sum(r["hitAt3"] is True for r in group),
                requestsWithSourceMatch=sum(r["hitAt3"] is not None for r in group),
                validQuotedRuns=sum(r["groundedSteps"] is True for r in group),
                runsWithSelection=sum(r["selectedId"] is not None for r in group),
                invalidCardCount=sum(len(r["invalidCardIds"]) for r in group),
                wrongReviewedCards=sum(len(r["wrongProductIds"]) for r in group),
                unreviewedCards=sum(len(r["unreviewedCardIds"]) for r in group),
                reviewedCards=sum(r["cardCount"] - len(r["invalidCardIds"]) - len(r["unreviewedCardIds"]) for r in group),
                cardCount=sum(r["cardCount"] for r in group))
        report.setdefault(split, {})[arm] = metrics
    return report


# 신원·판매 상태·재료명이 모두 맞는 상품만 이 원문 인용의 구매 후보로 인정한다.
def verified_card_source(index, source, quote, product_id):
    if not source or not quote or quote not in source["ingredientsText"]:
        return False
    keys = {entry["key"] for entry in source["ingredientEvidence"] if entry["quote"] == quote
            and entry["key"] in source["ingredientKeys"]}
    if len(keys) != 1:
        return False
    query = {"bool": {"filter": [{"term": {"productId": product_id}},
                                 {"term": {"normalizedIngredientName": keys.pop()}},
                                 {"terms": {"status": ACTIVE}}, {"range": {"price": {"gte": 0}}}]}}
    hits = local_es("POST", f"/{index}/_search", {"size": 1, "_source": ["productName"], "query": query})["hits"]["hits"]
    return bool(hits and hits[0]["_id"] == product_id and (hits[0]["_source"].get("productName") or "").strip())


# 실제 응답의 후보·원문 근거·구매 카드를 기준 데이터와 대조하고 관측 누락을 집계한다.
def score(folder, trace_path, repeats, recipe_index=None, split="all", case_id=None, card_labels=None):
    manifest, inputs, labels = load_set(folder, recipe_index)
    docs = documents(manifest["evaluatedIndex"])
    require_keyword_fields(manifest["evaluatedIndex"], "ingredientKeys", "stepIngredientKeys")
    require_keyword_fields(manifest["productIndex"], "normalizedIngredientName")
    if split != "all":
        inputs = [c for c in inputs if c["split"] == split]
    if case_id:
        inputs = [c for c in inputs if c["caseId"] == case_id]
    known_cases = {case["caseId"]: case for case in inputs}
    basket_keys = {case["caseId"]: set(basket_ingredients(manifest["productIndex"], case["products"])) for case in inputs}
    card_reviews = {(term, pid): answer or pid in PREPARABLE_CARDS.get(term, set()) for cases in (CARD_CASES, FOLLOWUP_CASES)
                    for term, candidates in cases.items() for pid, answer in candidates}
    card_reviews.update({(term, pid): answer or pid in PREPARABLE_CARDS.get(term, set()) for term, pairs in RETRIEVED_LABELS.items()
                         for pid, answer in pairs.items()})
    turn_reviews = {}
    if card_labels:
        for item in read(card_labels):
            key = (item["ingredient"], item["productId"])
            reviews = card_reviews
            if "caseId" in item or "turn" in item:
                reviews = turn_reviews
                key = (item["caseId"], item["turn"], *key)
            if type(item["matches"]) is not bool or (key in reviews and item["matches"] != reviews[key]):
                raise ValueError("Invalid or conflicting independent product judgement")
            reviews[key] = item["matches"]
    seen, scores = set(), []
    records = [json.loads(line) for line in trace_path.read_text().splitlines()]
    previous_selections = {(r["caseId"],r["arm"],r["run"],r["turn"]): r.get("selectedId") for r in records}
    for record in records:
        case_id, turn, run, arm = (record[k] for k in ["caseId", "turn", "run", "arm"])
        case = known_cases[case_id]
        if arm not in {"baseline", "rag"} or not 1 <= run <= repeats or not 1 <= turn <= len(case["turns"]):
            raise ValueError("Invalid arm or observation number")
        identity = (case_id, turn, run, arm)
        if identity in seen:
            raise ValueError("Duplicate observation")
        seen.add(identity)
        prior = previous_selections.get((case_id, arm, run, turn - 1))
        asks_different = any("다른" in msg for msg in case["turns"][turn - 1]["messages"])
        # 조건부 정답은 같은 대화·같은 반복에서 직전에 실제로 노출한 ID에만 의존한다.
        allowed = [rid for rid in labels[case_id][turn - 1] if not (asks_different and rid == prior)]
        result = {"caseId": case_id, "turn": turn, "run": run, "arm": arm, "reason": record["reason"],
                  "elapsedMs": record["elapsedMs"], "inputTokens": record.get("inputTokens"),
                  "outputTokens": record.get("outputTokens"), "costUsd": record.get("costUsd")}
        result.update({k: record.get(k) for k in ("recipeName", "stages", "modelVersion", "review")})
        result["split"] = case["split"]
        if result["review"] is not None and not all(type(result["review"].get(k)) is bool
                for k in ("usesBasket", "meetsConditions")):
            raise ValueError("A manual review must record both independent human judgements")
        if arm == "rag":
            if record["recipeIndex"] != manifest["evaluatedIndex"]:
                raise ValueError("Trace and labels use different recipe snapshots")
            selected = record.get("selectedId")
            retrieval_observed = record["candidateIds"] is not None
            candidates = record["candidateIds"] or []
            source = docs.get(selected)
            evidence = record["evidenceSteps"]
            result["hasReference"] = bool(allowed)
            result["previousIdForDifferentRequest"] = prior if asks_different else None
            result["repeatedPreviousRecipe"] = bool(asks_different and prior and prior == selected)
            result["selectedId"] = selected
            result["candidatesWithinLimit"] = len(candidates) <= 3 and len(candidates) == len(set(candidates))
            result["retrievalObserved"] = retrieval_observed
            result["unknownCandidateIds"] = [key for key in candidates if key not in docs]
            excluded = set(case["turns"][turn - 1]["excluded"])
            remaining = basket_keys[case_id] - excluded
            result["outsideExactMatchIds"] = [rid for rid in candidates if rid in docs and (
                remaining.isdisjoint(docs[rid]["ingredientKeys"])
                or not excluded.isdisjoint(docs[rid]["ingredientKeys"] + docs[rid]["stepIngredientKeys"])
                or asks_different and rid == prior)]
            result["outsideReferenceIds"] = [rid for rid in candidates if rid not in allowed]
            result["hitAt3"] = bool(set(candidates[:3]).intersection(allowed)) if allowed and retrieval_observed else None
            result["suitableSelection"] = (selected in allowed and selected in candidates[:3] if allowed else not selected and
                                          record["reason"] in {"NO_RECIPE_MATCH", "NO_CONDITION_MATCH"})
            result["groundedSteps"] = bool(source and selected in candidates[:3] and evidence and
                all(type(s["number"]) is int and 1 <= s["number"] <= len(source["steps"]) and
                    source["steps"][s["number"] - 1] == s["text"] for s in evidence)) if selected else None
            if selected and not retrieval_observed:
                result["suitableSelection"] = None
                result["groundedSteps"] = None
            result["cardCount"] = len(record["cards"])
            invalid, wrong, unreviewed = [], [], []
            for card in record["cards"]:
                pid, item = card["productId"], card["ingredient"]
                judgement = turn_reviews.get((case_id, turn, item, pid))
                if judgement is None and not case["turns"][turn - 1]["messages"]:
                    judgement = card_reviews.get((item, pid))
                if not item or not verified_card_source(manifest["productIndex"], source, card.get("sourceText", item), pid):
                    invalid.append(pid)
                elif judgement is None:
                    unreviewed.append(pid)
                elif not judgement:
                    wrong.append(pid)
            result.update(invalidCardIds=invalid, wrongProductIds=wrong, unreviewedCardIds=unreviewed)
        scores.append(result)
    expected = sum(len(case["turns"]) for case in inputs) * repeats * 2
    output = {"expectedObservationCount": expected, "receivedObservations": len(seen),
              "missingObservations": expected - len(seen), "summary": endpoint_summary(scores, repeats), "runs": scores}
    write(folder / "endpoint-exact-scores.json", output)
    print(json.dumps({k: v for k, v in output.items() if k != "runs"}))


# 하위 명령에 따라 평가 데이터 고정, 검색 재현, 응답 수집 또는 채점을 실행한다.
def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--dir", type=Path, default=DEFAULT_DIR)
    p.add_argument("--case-set", choices=["original", "followup", "recipe"], default="original")
    p.add_argument("--repeats", type=int, default=3)
    p.add_argument("--recipe-index", help="Replay a concrete ES index whose source hash matches the frozen labels")
    sub = p.add_subparsers(dest="action", required=True)
    sub.add_parser("freeze").add_argument("--cases", type=Path, default=CASE_FILE)
    sub.add_parser("card-preparation").add_argument("--jar", type=Path, required=True)
    probe = sub.add_parser("card-probe", help="Run the real purchase confirmation on frozen candidates")
    probe.add_argument("--ready-only", action="store_true", help="Require already peeled quail eggs")
    probe.add_argument("--retrieved", action="store_true", help="Use real top-2 ES candidates instead of fixed pairs")
    probe.add_argument("--jar", type=Path, required=True)
    sub.add_parser("card-fixtures", help="Write verified candidate facts and separate expected IDs")
    sub.add_parser("retrieval")
    sub.add_parser("cart-rules")
    sub.add_parser("baseline").add_argument("--api-port", type=int, default=18094)
    rag = sub.add_parser("rag")
    rag.add_argument("--api-port", type=int, required=True)
    rag.add_argument("--app-log", type=Path, required=True)
    rag.add_argument("--interval-seconds", type=int, default=15)
    rag.add_argument("--case-id", help="Only replay this already frozen case for a targeted regression")
    scoring = sub.add_parser("score")
    scoring.add_argument("trace", type=Path)
    scoring.add_argument("--card-labels", type=Path, help="Independent judgements: ingredient, productId, matches (bool); optional caseId and turn for chat")
    scoring.add_argument("--split",choices=["all","dev","holdout"],default="all")
    scoring.add_argument("--case-id")
    args = p.parse_args()
    if args.repeats < 1:
        p.error("--repeats must be positive")
    case_set = {"original": CARD_CASES, "followup": FOLLOWUP_CASES, "recipe": FISH_CASES}[args.case_set]
    if args.action == "card-fixtures":
        write_card_fixtures(args.dir, case_set)
    elif args.action == "card-preparation":
        check_preparable_products(args.dir, args.jar)
    elif args.action == "card-probe":
        if args.ready_only and args.case_set != "original":
            p.error("--ready-only requires a case set containing quail eggs")
        if args.retrieved and args.case_set != "original":
            p.error("Search-result labels are frozen for the original case set")
        probe_cards(args.dir, args.jar, args.repeats, args.retrieved, case_set, args.ready_only)
    elif args.action == "freeze":
        freeze(args.dir, args.cases)
    elif args.action == "retrieval":
        retrieval(args.dir, args.repeats, args.recipe_index)
    elif args.action == "baseline":
        collect_baseline(args.dir, args.repeats, args.api_port)
    elif args.action == "rag":
        if args.interval_seconds < 0:
            p.error("--interval-seconds must be nonnegative")
        capture_rag(args.dir, args.api_port, args.app_log, args.repeats, args.interval_seconds, args.case_id)
    elif args.action == "cart-rules":
        check_cart_rules(args.dir, args.recipe_index)
    else:
        score(args.dir, args.trace, args.repeats, args.recipe_index, args.split, args.case_id, args.card_labels)


if __name__ == "__main__":
    main()
