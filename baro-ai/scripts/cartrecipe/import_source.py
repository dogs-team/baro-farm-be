"""Load a downloaded public CSV or MFDS JSON response into the isolated local MySQL volume.

Usage: python3 import_source.py wholesale path/to/products.csv
       python3 import_source.py expert path/to/recipes.csv
       python3 import_source.py mfds path/to/sample.json
       python3 import_source.py forest path/to/forest.json
       python3 import_source.py publish-recipes EXPERT_SHA256 MFDS_SHA256 [FOREST_SHA256]
Publishing uses OPENAI_API_KEY and caches verified ingredient evidence in BARO_RECIPE_INGREDIENT_CACHE
(default ~/.cache/baro-ai/recipe-ingredients). A failed extraction leaves the existing recipe alias in place.
The primary key includes the source file digest so replay preserves existing snapshots.
"""
import argparse
import csv
import hashlib
import html
import json
import os
import re
import subprocess
import sys
import unicodedata
import urllib.error
import urllib.request
from collections import Counter
from pathlib import Path

from normalize_ingredients import enrich_recipe

CATALOG = {
    "wholesale": ("https://www.data.go.kr/data/15151266/fileData.do", "판매상품명"),
    "expert": ("https://www.data.go.kr/data/15050910/fileData.do", "제목"),
    "forest": ("https://www.data.go.kr/data/15172764/fileData.do", "title"),
    "mfds": ("https://www.data.go.kr/data/15060073/openapi.do", "RCP_NM"),
}
MYSQL = ["docker", "exec", "-i", "baro-ai-recipe-mysql", "mysql",
         "--default-character-set=utf8mb4", "--batch", "--skip-column-names", "baro_ai_recipe"]


# 제공처의 파일 형식에 맞춰 공개 원본 데이터를 행 단위로 읽는다.
def rows_for(kind, path):
    if kind == "forest":
        rows = json.loads(path.read_text(encoding="utf-8-sig"))
        if not isinstance(rows, list):
            raise ValueError("Expected forest recipe array")
        yield from rows
        return
    if kind == "mfds":
        response = json.loads(path.read_text(encoding="utf-8"))["COOKRCP01"]
        if response["RESULT"]["CODE"] != "INFO-000":
            raise ValueError("MFDS did not report a successful response")
        yield from response["row"]
        return
    with path.open(encoding="cp949", newline="") as stream:
        reader = csv.DictReader(stream)
        if CATALOG[kind][1] not in (reader.fieldnames or ()):
            raise ValueError("Expected CSV header missing")
        yield from reader


def catalog_source_rows(kind, path):
    """Preserve upstream row numbers used in product IDs when omitting ornamental flowers."""
    for number, row in enumerate(rows_for(kind, path), 1):
        if kind == "wholesale" and row.get("품목", "").strip() == "장미" and row.get("품종", "").strip() in {
                "장미(스탠다드)", "장미(스프레이)"}:
            continue
        yield number, row


# 한글과 인용 부호를 보존하도록 UTF-8 바이트를 MySQL 문자열 식으로 표현한다.
def sql_text(value):
    return "CONVERT(X'" + value.encode("utf-8").hex() + "' USING utf8mb4)"


# 원문 번호를 따라 조리 단계를 분리한다. 번호가 건너뛰거나 본문이 비면 예외를 낸다.
def numbered_steps(text, *, boundary_text=None):
    # 1. 첫 단계의 번호 표기를 확인한다
    # 아라비아 숫자로 번호를 매긴 원문의 ①·②는 앞 단계를 참조하는 본문이다.
    bullets = r"[•·●▪‣][^\S\r\n]*"
    decimal = r"(?<![0-9])(?<![0-9]\.)[0-9]{1,2}[.)](?![0-9])"
    circled = "①②③④⑤⑥⑦⑧⑨⑩⑪⑫⑬⑭⑮⑯⑰⑱⑲⑳"
    solid_circled = "❶❷❸❹❺❻❼❽❾❿"
    scan = text if boundary_text is None else boundary_text
    first = re.match(rf"\s*(?:{bullets})?(?P<label>{decimal}|[{circled}{solid_circled}](?!\S))", scan)
    if first is None:
        raise ValueError("no_numbered_steps_from_start")
    label = first["label"]
    if label[0].isascii():
        marker = rf"(?:{bullets})?(?P<label>{decimal})"
    else:
        # 동그라미 번호도 목록 시작·줄바꿈·문장 끝에서만 새 단계로 읽는다.
        # ❶ 계열로 번호를 매긴 원문의 ① 계열은 같은 번호라도 본문 참조다.
        alphabet = circled if label in circled else solid_circled
        boundary = r"(?:\A|(?<=[.!?\n\r]))[^\S\r\n]*"
        marker = rf"(?:{boundary}(?:{bullets})?|{bullets})(?P<label>[{alphabet}])(?!\S)"

    # 2. 단계의 번호와 본문을 검사한다
    # 번호가 빠졌으면 채워 넣지 않고 원본을 검토할 수 있도록 보류한다.
    markers = list(re.finditer(marker, scan))
    steps = []
    for index, match in enumerate(markers):
        token = match["label"]
        number = int(token[:-1]) if token[0].isascii() else int(unicodedata.numeric(token))
        if number != index + 1:
            raise ValueError("nonconsecutive_steps")
        end = markers[index + 1].start() if index + 1 < len(markers) else len(text)
        step = text[match.end():end].strip()
        if not step:
            raise ValueError("empty_step")
        steps.append(step)
    return steps


# HTML 태그를 걷어 내고 문자 참조를 복원해 원문 텍스트를 얻는다.
def plain_text(fragment):
    # The CSV mixes literal HTML breaks with escaped Korean punctuation.
    return html.unescape(re.sub(r"<[^>]+>", " ", fragment)).strip()


# 농정원 조리 원문의 대체 번호 표기와 번호 없는 목록을 감지한다.
EXPERT_NUMBER = re.compile(r"(?:\A|(?<=[.!?\r\n]))[^\S\r\n]*(\d{1,2})[.),:ㅡ](?!\d)")
EXPERT_BULLET = re.compile(r"(?:\A|(?<=[.!?\r\n]))[^\S\r\n]*[ㅁ□•]")
# 조리문 안에서 뒤늦게 등장한 숫자 목록도 검사한다. 순서를 알 수 없으면 산문으로 묶지 않는다.
EMBEDDED_NUMBER = re.compile(r"(?:\A|(?<=[\s.!?\[•ㅁ□]))[^\S\r\n]*(?:\d{1,2}[.),:ㅡ](?!\d)|[①-⑳❶-❿](?!\S))")
# 조리 과정 칸에 섞인 안내·재료표만으로는 산문 조리법을 만들지 않는다.
COOKING_ACTION = re.compile(r"씻|썰|다지|끓|볶|삶|데치|데쳐|굽|구워|튀기|섞|버무|절이|절여|익히|담|찐다|붓|넣|저어|졸이|조리|걸러|우려")
# 제목에 실린 요리 이름이 새 구간마다 반복되면 여러 요리의 개별 조리법일 수 있다.
DISH_HEADING = re.compile(r"(?:\A|(?<=[.!?\r\n]))\s*\*?\s*([가-힣][가-힣 ]{1,16})\s*:\s*")
# 해당 재료를 대체하는 설명으로 바로 시작하면 본 조리법이 따로 있는지 구분해야 한다.
SUBSTITUTION_START = re.compile(r"^[^.!?\r\n]{1,25}\s대신\s*,")


# 줄바꿈과 블록 끝을 보존해 번호가 시작하는 위치를 찾을 수 있게 한다.
def block_text(fragment):
    return plain_text(re.sub(r"<br\b[^>]*>|</(?:p|li|div|tr|h[1-6])\s*>", "\n", fragment, flags=re.I))


# 문단의 상위 번호와 첫 문단의 하위 번호를 확인하고 원래 문단 순서로 반환한다.
def nested_expert_steps(scan):
    # 1. 문단별 상위 번호를 검사한다
    # 1.1.로 시작한 원문은 첫 문단 안에 하위 목록이 있고, 다음 문단부터 상위 목록이 이어진다.
    paragraphs = re.split(r"\n[^\S\r\n]*\n", scan)
    steps = []
    for number, paragraph in enumerate(paragraphs, start=1):
        match = re.match(r"\s*(\d{1,2})\.", paragraph)
        if not match or int(match[1]) != number:
            raise ValueError("nonconsecutive_steps")
        text = paragraph[match.end():].strip()
        if not text:
            raise ValueError("empty_step")
        steps.append(text)

    # 2. 첫 문단의 하위 번호도 확인하고 나머지 문단의 모호한 번호는 보류한다
    numbered_steps(steps[0])
    if any(EMBEDDED_NUMBER.search(step) for step in steps[1:]):
        raise ValueError("ambiguous_step_numbering")
    return steps


# 전문가 원문의 목록·문단 표기를 해석한다. 한 요리의 단계인지 확인하기 어려운 경우는 제외한다.
def expert_steps(fragment, title):
    # 1. 번호가 있는 원문은 연속성을 확인한다
    body = plain_text(fragment)
    scan = block_text(fragment)
    try:
        return numbered_steps(body, boundary_text=scan)
    except ValueError as error:
        if str(error) != "no_numbered_steps_from_start":
            raise

    # 2. 특수한 번호와 원문 글머리표를 읽는다
    if scan.startswith("1.1.") and re.search(r"\n[^\S\r\n]*\n", scan):
        return nested_expert_steps(scan)
    bullets = EXPERT_BULLET.match(scan)
    markers = []
    if EXPERT_NUMBER.match(scan):
        markers = list(EXPERT_NUMBER.finditer(scan))
        if [int(match[1]) for match in markers] != list(range(1, len(markers) + 1)):
            raise ValueError("nonconsecutive_steps")
    elif bullets:
        markers = list(EXPERT_BULLET.finditer(scan))

    if markers:
        steps = [
            body[match.end():markers[i + 1].start() if i + 1 < len(markers) else len(body)].strip()
            for i, match in enumerate(markers)
        ]
        if any(not step for step in steps):
            raise ValueError("empty_step")
        if any(EMBEDDED_NUMBER.match(step) for step in steps):
            raise ValueError("ambiguous_step_numbering")
        if bullets:
            for number, step in enumerate(steps, start=1):
                references = re.findall(r"[①-⑳❶-❿]", step)
                if any(unicodedata.numeric(ref) >= number for ref in references):
                    raise ValueError("unresolved_step_reference")
        return steps

    # 3. 번호 없는 조리문은 제공처가 구분한 조리 과정 칸 전체를 보존한다
    # 앞부분이 누락된 수열이나 여러 요리의 번호 목록을 하나의 단계로 넣지 않는다.
    if EMBEDDED_NUMBER.search(scan) or not COOKING_ACTION.search(body):
        raise ValueError("no_numbered_steps_from_start")
    compact_title = re.sub(r"\s+", "", title)
    headings = {"".join(label.split()) for label in DISH_HEADING.findall(scan)}
    if sum(heading in compact_title for heading in headings) > 1:
        raise ValueError("multiple_recipes_in_one_row")
    if SUBSTITUTION_START.match(body) and body.count("대신") > 1 and not re.search(r"[.!?]\s+\S", body):
        raise ValueError("substitution_only_method")
    return [body]


# 블로그형 농정원 원문의 개별 발췌 구간. 원본 파일 해시가 다르면 적용하지 않는다.
ARTICLE_SECTIONS_PATH = Path(__file__).with_name("expert_article_sections.json")
# 같은 행의 번호들만 검사해 소수점이나 본문 중간의 단계 참조를 번호로 읽지 않는다.
ARTICLE_NUMBER = re.compile(r"^(\d{1,2})\s*(?:\.+|[),:])(?!\d)\s*")


# 사전에 검토한 문단 범위와 인용만 사용해 기사에서 재료표와 순서 있는 조리 단계를 뽑는다.
def article_parts(fragment, ingredient_ranges, method_ranges, *, ingredient_texts=()):
    # 1. 원문에서 검토한 재료와 조리 문단을 뽑는다
    lines = [line.strip() for line in block_text(fragment).splitlines() if line.strip()]
    if (not method_ranges or not (ingredient_ranges or ingredient_texts)
        or any(not 0 <= start < end <= len(lines) for start, end in [*ingredient_ranges, *method_ranges])):
        raise ValueError("invalid_article_sections")
    # 별도 재료표가 없는 글은 본문에 실제로 적힌 식재료와 분량만 발췌한다.
    if any(not text.strip() or not any(text in line for line in lines) for text in ingredient_texts):
        raise ValueError("ingredient_excerpt_missing_in_source")
    ingredient_lines = [line for start, end in ingredient_ranges for line in lines[start:end]]
    ingredients = "\n".join([*ingredient_lines, *ingredient_texts])
    method = [line for start, end in method_ranges for line in lines[start:end]]

    # 2. 번호가 있는 본문은 연속성을 검사한다
    marked = [(line_no, match) for line_no, line in enumerate(method) if (match := ARTICLE_NUMBER.match(line))]
    if not marked:
        return ingredients, ["\n".join(method)]
    if [int(match[1]) for _, match in marked] != list(range(1, len(marked) + 1)):
        raise ValueError("nonconsecutive_steps")
    steps = []
    for i, (line_no, match) in enumerate(marked):
        end = marked[i + 1][0] if i + 1 < len(marked) else len(method)
        text = method[line_no][match.end():]
        step = "\n".join([text, *method[line_no + 1:end]]).strip()
        if not step:
            raise ValueError("empty_step")
        steps.append(step)
    # 번호 앞에 따로 적은 손질·소스 조리는 1번에 함께 담아 원문의 번호를 유지한다.
    if preparation := method[:marked[0][0]]:
        steps[0] = "\n".join([*preparation, steps[0]])
    return ingredients, steps


# 산림 레시피 원본의 제목·재료·단계를 검증하고 검색 문서에 사용할 필드로 옮긴다.
def forest_recipe(row):
    recipe = row.get("recipe") or {}
    identifier = recipe.get("idx")
    if type(identifier) is not int or identifier <= 0:
        raise ValueError("missing_id")
    title = (recipe.get("title") or "").strip()
    if not title:
        raise ValueError("missing_title")
    url = recipe.get("url")
    if url != f"https://foresthealingfood.kr/library/recipes/{identifier}" or row.get("source") != url:
        raise ValueError("unverified_source_url")

    scales = row.get("scales") or []
    servings = [s.get("serving_count") for s in scales]
    if not servings or any(type(n) is not int or n <= 0 for n in servings):
        raise ValueError("missing_serving")
    if len(set(servings)) != len(servings):
        raise ValueError("duplicate_serving")
    # Favor the explicitly advertised base, then the smallest published serving.
    # Keep ingredients and steps in this same scale even if another scale has more detail.
    chosen = min(scales, key=lambda s: (s["serving_count"] != recipe.get("base_serving"), s["serving_count"]))
    ingredients = []
    for item in chosen.get("ingredients") or []:
        name = (item.get("name") or "").strip()
        if not name:
            raise ValueError("missing_ingredient_name")
        amount = item.get("amount")
        quantity = (str(amount) if amount is not None else "") + (item.get("unit") or "")
        group, note = item.get("group") or "", item.get("note") or ""
        ingredients.append(f"{group + ': ' if group else ''}{name} {quantity}{' (' + note + ')' if note else ''}".strip())
    raw_steps = chosen.get("steps") or []
    if not ingredients or not raw_steps:
        raise ValueError("missing_ingredients_or_steps")
    if [step.get("step_no") for step in raw_steps] != list(range(1, len(raw_steps) + 1)):
        raise ValueError("nonconsecutive_steps")
    steps = []
    for step in raw_steps:
        if not (step.get("body") or "").strip():
            raise ValueError("empty_step")
        steps.append("\n".join(text.strip() for key in ("title", "body", "tip")
                               if (text := step.get(key)) and text.strip()))
    return {"recipeId": f"FOREST:{identifier}", "title": title, "ingredientsText": "\n".join(ingredients),
            "steps": steps, "sourceUrl": url, "sourceCredit": "한국산림복지진흥원 · 산림치유음식 공모전 수상작 레시피 · 공공누리 제1유형",
            "servingCount": chosen["serving_count"], "sourceTip": chosen.get("tip") or ""}


# 제공처별 행을 공통 레시피 문서로 변환하고 원본 파일 해시와 행 번호를 붙인다.
def recipe_document(kind, digest, number, row):
    if kind == "forest":
        return {**forest_recipe(row), "sourceKind": kind, "sourceHash": digest, "sourceRow": number}
    if kind == "expert":
        parts = row["내용"].split("||")
        title = row["제목"].strip()
        if len(parts) == 5:
            ingredients = plain_text(parts[3])
            if not ingredients or not plain_text(parts[2]):
                raise ValueError("missing_ingredients_or_steps")
            steps = expert_steps(parts[2], title)
            credit = plain_text(parts[4])
        else:
            manifest = json.loads(ARTICLE_SECTIONS_PATH.read_text(encoding="utf-8"))
            sections = manifest.get(digest, {}).get(str(number))
            if sections is None:
                raise ValueError("unstructured_source")
            # 제목 칸이 비어 있는 글은 원문에 따로 적힌 제목만 사용한다.
            if not title and (heading := sections.get("title")):
                if not any(heading == line.strip() for line in block_text(row["내용"]).splitlines()):
                    raise ValueError("title_excerpt_missing_in_source")
                title = heading
            ingredients, steps = article_parts(
                row["내용"], sections.get("ingredients", ()), sections["method"],
                ingredient_texts=sections.get("ingredientTexts", ()),
            )
            credit = "농림수산식품교육문화정보원 · 고수요리법"
        # This provider has no recipe ID. Keep the original row as a locator separately.
        identity = json.dumps([title, row["등록일"], row["내용"]], ensure_ascii=False)
        key = "EXPERT:" + hashlib.sha256(identity.encode()).hexdigest()
    else:
        title = row["RCP_NM"].strip()
        ingredients = row["RCP_PARTS_DTLS"].strip()
        numbered = [(i, row.get(f"MANUAL{i:02}", "").strip()) for i in range(1, 21)]
        numbered = [(i, step) for i, step in numbered if step]
        if not ingredients or not numbered:
            raise ValueError("missing_ingredients_or_steps")
        if [i for i, _ in numbered] != list(range(1, len(numbered) + 1)):
            raise ValueError("nonconsecutive_steps")
        steps = [step for _, step in numbered]
        key = "MFDS:" + str(row["RCP_SEQ"])
        credit = "식품의약품안전처"
    if not title:
        raise ValueError("missing_title")
    return {"recipeId": key, "title": title, "ingredientsText": ingredients, "steps": steps,
            "sourceUrl": CATALOG[kind][0], "sourceCredit": credit, "sourceKind": kind,
            "sourceHash": digest, "sourceRow": number}


# 지정한 파일 해시의 원본 행만 읽어 행 번호와 JSON 본문을 순서대로 반환한다.
def recipes_from_mysql(kind, digest):
    if not re.fullmatch("[0-9a-f]{64}", digest):
        raise ValueError("Expected a SHA-256 source digest")
    sql = (f"SELECT row_num,HEX(CAST(payload AS CHAR CHARACTER SET utf8mb4)) FROM collected_source_rows "
           f"WHERE source_kind='{kind}' AND file_sha256='{digest}' ORDER BY row_num;")
    rows = subprocess.run(MYSQL, input=sql, text=True, capture_output=True, check=True).stdout
    if not rows.strip():
        raise ValueError(f"Source snapshot not found: {kind} {digest}")
    for line in rows.splitlines():
        number, encoded = line.split("\t")
        yield int(number), json.loads(bytes.fromhex(encoded))


# 로컬 Elasticsearch에 JSON 또는 대량 색인용 NDJSON을 보내고 JSON 응답을 읽는다.
def local_es(method, path, payload=None, ndjson=False):
    body = payload if ndjson else json.dumps(payload, ensure_ascii=False) if payload is not None else None
    request = urllib.request.Request("http://127.0.0.1:19200" + path,
        data=body.encode() if body is not None else None, method=method,
        headers={"Content-Type": "application/x-ndjson" if ndjson else "application/json"})
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


# 인덱스나 별칭의 조회 결과를 반환한다. 아직 생성되지 않아 404이면 빈 사전이다.
def existing_es(path):
    try:
        return local_es("GET", path)
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return {}
        raise


# 검증된 원문으로 스냅샷 인덱스를 만들고 저장 건수를 대조한 후 recipe 별칭을 전환한다.
def publish_recipes(expert_digest, mfds_digest, forest_digest=None):
    documents = {}
    report = {}
    # 1. 지정한 원본을 문서로 변환하고 ID가 충돌하거나 조리 단계를 검증할 수 없는 행을 제외한다.
    sources = [("expert", expert_digest), ("mfds", mfds_digest)]
    if forest_digest:
        sources.append(("forest", forest_digest))
    for kind, digest in sources:
        counts = Counter()
        rows = list(recipes_from_mysql(kind, digest))
        forest_ids = Counter((row.get("recipe") or {}).get("idx") for _, row in rows) if kind == "forest" else {}
        for number, row in rows:
            counts["read"] += 1
            if kind == "forest" and forest_ids[(row.get("recipe") or {}).get("idx")] > 1:
                counts["excluded_conflicting_id"] += 1
                continue
            try:
                doc = recipe_document(kind, digest, number, row)
            except ValueError as error:
                counts["excluded_" + str(error)] += 1
                continue
            if doc["recipeId"] in documents:
                counts["excluded_duplicate"] += 1
                continue
            documents[doc["recipeId"]] = doc
            counts["indexed"] += 1
        report[kind] = dict(counts)
    if not documents:
        raise ValueError("No eligible recipes")
    # 2. 문서와 매핑으로 스냅샷 이름을 정하고 해당 인덱스에 원문을 묶어서 저장한다.
    records = list(documents.values())
    cache = Path(os.environ.get("BARO_RECIPE_INGREDIENT_CACHE",
                                Path.home() / ".cache/baro-ai/recipe-ingredients"))
    for doc in records:
        enrich_recipe(doc, cache)
    text_mapping = {"type": "text", "analyzer": "nori"}
    properties = {k: {"type": "keyword"} for k in ("recipeId", "sourceUrl", "sourceKind", "sourceHash")}
    properties.update(title=text_mapping, ingredientsText=text_mapping, steps=text_mapping,
                      sourceRow={"type": "integer"}, sourceCredit={"type": "keyword", "index": False})
    properties.update(normalizationVersion={"type": "keyword"}, ingredientKeys={"type": "keyword"},
                      stepIngredientKeys={"type": "keyword"}, stepIngredientEvidence={"type": "object", "enabled": False},
                      ingredientEvidence={"type": "object", "enabled": False})
    if forest_digest:
        properties.update(servingCount={"type": "integer"}, sourceTip={"type": "text", "index": False})
    mapping = {"mappings": {"dynamic": "strict", "properties": properties}}
    snapshot = json.dumps([mapping, records], sort_keys=True, ensure_ascii=False).encode()
    index = "recipe-snapshot-" + hashlib.sha256(snapshot).hexdigest()[:24]
    if not existing_es("/" + index):
        local_es("PUT", "/" + index, mapping)
    for start in range(0, len(records), 100):
        lines = []
        for doc in records[start:start + 100]:
            lines.extend([json.dumps({"index": {"_id": doc["recipeId"]}}), json.dumps(doc, ensure_ascii=False)])
        result = local_es("POST", "/" + index + "/_bulk", "\n".join(lines) + "\n", ndjson=True)
        if result["errors"]:
            raise RuntimeError("Recipe bulk indexing failed; alias not changed")
    local_es("POST", "/" + index + "/_refresh")
    if local_es("GET", "/" + index + "/_count")["count"] != len(records):
        raise RuntimeError("Recipe index count mismatch; alias not changed")
    # 3. 저장 건수 검사를 통과한 인덱스로 recipe 별칭을 전환한다.
    old = existing_es("/_alias/recipe")
    if set(old) != {index}:
        actions = [{"remove": {"index": name, "alias": "recipe"}} for name in old if name != index]
        actions.append({"add": {"index": index, "alias": "recipe"}})
        local_es("POST", "/_aliases", {"actions": actions})
    print(json.dumps({"index": index, "counts": report}, ensure_ascii=False))


# 원본 행을 적재하거나, publish-recipes 명령이면 이미 적재한 원본으로 검색 인덱스를 게시한다.
def main():
    if sys.argv[1:2] == ["publish-recipes"]:
        args = argparse.ArgumentParser(description="Publish MySQL recipe snapshots to the local recipe index")
        args.add_argument("expert_sha256")
        args.add_argument("mfds_sha256")
        args.add_argument("forest_sha256", nargs="?")
        snapshots = args.parse_args(sys.argv[2:])
        publish_recipes(snapshots.expert_sha256, snapshots.mfds_sha256, snapshots.forest_sha256)
        return
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kind", choices=CATALOG)
    parser.add_argument("source", type=Path)
    args = parser.parse_args()
    source_hash = hashlib.sha256(args.source.read_bytes()).hexdigest()
    source_url, title_column = CATALOG[args.kind]
    subprocess.run(MYSQL, input="""CREATE TABLE IF NOT EXISTS collected_source_rows (
      source_kind VARCHAR(16) NOT NULL, file_sha256 CHAR(64) NOT NULL, row_num INT NOT NULL,
      source_url VARCHAR(250) NOT NULL, original_title TEXT NOT NULL, payload JSON NOT NULL,
      PRIMARY KEY (source_kind,file_sha256,row_num)
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;""", text=True, check=True)
    prefix = "INSERT INTO collected_source_rows VALUES "
    suffix = " ON DUPLICATE KEY UPDATE row_num=collected_source_rows.row_num;\n"
    with subprocess.Popen(MYSQL, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as mysql:
        values = []
        count = 0
        try:
            mysql.stdin.write("START TRANSACTION;\n")
            for number, row in catalog_source_rows(args.kind, args.source):
                count += 1
                raw = json.dumps(row, ensure_ascii=False, separators=(",", ":"))
                original_title = (row.get("recipe") or {}).get("title") or "" if args.kind == "forest" else row[title_column]
                values.append(f"('{args.kind}','{source_hash}',{number},'{source_url}',"
                              f"{sql_text(original_title)},{sql_text(raw)})")
                if len(values) == 250:
                    mysql.stdin.write(prefix + ",".join(values) + suffix)
                    values.clear()
            if values:
                mysql.stdin.write(prefix + ",".join(values) + suffix)
            if not count:
                raise ValueError("No source rows")
            mysql.stdin.write(f"SELECT COUNT(*) FROM collected_source_rows WHERE source_kind='{args.kind}' "
                              f"AND file_sha256='{source_hash}';\n")
            mysql.stdin.write("COMMIT;\n")
            mysql.stdin.close()
            stored = mysql.stdout.read().strip()
            if mysql.wait() or stored != str(count):
                raise RuntimeError(f"Import count mismatch: input={count}, stored={stored!r}")
        finally:
            if not mysql.stdin.closed:
                mysql.stdin.close()
    print(json.dumps({"source": args.kind, "file_sha256": source_hash, "rows": count}, ensure_ascii=False))


if __name__ == "__main__":
    main()
