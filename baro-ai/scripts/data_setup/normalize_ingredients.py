"""Publish-time ingredient extraction. Keep source evidence and reuse verified results."""
import hashlib
import json
import os
import re
import subprocess
import tempfile
from functools import cache
from pathlib import Path
from urllib.request import Request, urlopen

VERSION = "recipe-ko-v3"
MODEL = "gpt-6-luna"
MAIN = Path(__file__).resolve().parents[2] / "src/main"
PROMPTS = MAIN / "java/com/barofarm/ai/ingredient/prompt/IngredientPrompts.java"
FORMS = json.loads((MAIN / "resources/ingredients/forms.json").read_text(encoding="utf-8"))
PAIR = {"type": "object", "properties": {k: {"type": "string"} for k in ("key", "quote")},
        "required": ["key", "quote"], "additionalProperties": False}
STEP = {**PAIR, "properties": {**PAIR["properties"], "stepNumber": {"type": "integer", "minimum": 1}},
        "required": [*PAIR["required"], "stepNumber"]}
SCHEMA = {"type": "object", "properties": {
    "ingredients": {"type": "array", "items": PAIR}, "steps": {"type": "array", "items": STEP}},
    "required": ["ingredients", "steps"], "additionalProperties": False}


@cache
def recipe_instructions():
    """원문을 추출할 때만 Java 원본에서 지시문을 한 번 읽는다."""
    try:
        result = subprocess.run(["java", str(PROMPTS)], check=True, stdout=subprocess.PIPE, timeout=30)
    except (OSError, subprocess.SubprocessError) as error:
        raise RuntimeError(f"재료 추출 지시문을 읽을 수 없습니다. JDK 21과 {PROMPTS}을 확인하세요.") from error
    return result.stdout.decode("utf-8")


def form_of(text):
    return next((form["name"] for form in FORMS["forms"]
                 if any(label in text for label in form["labels"])), "INGREDIENT")


def complete_quote(source, quote, *, ingredient_list=False):
    # ‘토마토 케첩’에서 ‘토마토’만 잘라 원물로 색인하는 경우를 구분한다.
    labels = tuple(label for form in FORMS["forms"] for label in form["labels"])
    check_ending = ingredient_list and "가" <= quote[-1] <= "힣"
    for match in re.finditer(re.escape(quote), source):
        suffix = source[match.end():]
        if check_ending and not re.match(QUOTE_END, suffix):
            continue
        if not suffix.lstrip(" \t").startswith(labels):
            return True
    return False


# 서술형 재료표는 재료명이나 분량 뒤에 조사·종결어미가 붙는다.
QUOTE_END = r"(?:으로|이랑|랑|은|는|이|가|을|를|와|과|도|에|만|이에요|예요|입니다)?(?![가-힣])"


def ingredient_identity(key, quote):
    for prefix in FORMS["preparedPrefixes"]:
        if key.startswith(prefix) and key[len(prefix):].strip():
            key = key[len(prefix):].strip()
            break
    key = FORMS["aliases"].get(key, key)
    # 재료 하나의 표기에서 분량·괄호 뒤의 다른 재료까지 형태 근거로 삼지 않는다.
    name = re.split(r"[0-9(（,·]", quote, maxsplit=1)[0].strip()
    form = form_of(name)
    if form != "INGREDIENT" and form_of(key) != form:
        return None
    return key, form_of(key)


def extraction_request(doc):
    return {"model": MODEL, "store": False, "reasoning_effort": "none",
            "messages": [{"role": "system", "content": recipe_instructions()},
                         {"role": "user", "content": json.dumps(
                             {k: doc[k] for k in ("ingredientsText", "steps")}, ensure_ascii=False)}],
            "response_format": {"type": "json_schema", "json_schema": {
                "name": "recipe_ingredients", "strict": True, "schema": SCHEMA}}}


def extract_recipe(doc):
    request = Request("https://api.openai.com/v1/chat/completions",
                      data=json.dumps(extraction_request(doc)).encode(),
                      headers={"Content-Type": "application/json",
                               "Authorization": "Bearer " + os.environ["OPENAI_API_KEY"]})
    with urlopen(request, timeout=90) as response:
        return json.loads(json.load(response)["choices"][0]["message"]["content"])


def extraction_path(doc, cache):
    payload = json.dumps([VERSION, FORMS, extraction_request(doc)], ensure_ascii=False, sort_keys=True).encode()
    return cache / (hashlib.sha256(payload).hexdigest() + ".json")


def enrich_recipe(doc, cache, extract=extract_recipe):
    path = extraction_path(doc, cache)
    cache.mkdir(parents=True, exist_ok=True)
    cached = path.is_file()
    result = json.loads(path.read_text()) if cached else extract(doc)
    ingredients, steps = [], []
    for field, sources in (("ingredients", [doc["ingredientsText"]]), ("steps", doc["steps"])):
        if not isinstance(result.get(field), list):
            raise ValueError(f"{doc['recipeId']}: missing {field}")
        for pair in result[field]:
            key, quote = pair["key"], pair["quote"]
            if (not isinstance(key, str) or not key or key != key.strip()
                    or not isinstance(quote, str) or not quote.strip() or not any(quote in src for src in sources)):
                if field == "steps":
                    continue
                raise ValueError(f"{doc['recipeId']}: invalid {field} evidence")
            if field == "ingredients" and not complete_quote(sources[0], quote, ingredient_list=True):
                continue
            identity = ingredient_identity(key, quote)
            if identity is None:
                continue
            key, form = identity
            if field == "ingredients":
                ingredients.append({"key": key, "quote": quote, "form": form})
            else:
                number = pair.get("stepNumber")
                if type(number) is int and 1 <= number <= len(sources) and complete_quote(sources[number - 1], quote):
                    entry = {"stepNumber": number, "key": key, "quote": quote}
                    if entry not in steps:
                        steps.append(entry)
    quoted = {}
    for pair in result["ingredients"]:
        if quoted.setdefault(pair["quote"], pair["key"]) != pair["key"]:
            raise ValueError(f"{doc['recipeId']}: one ingredient quote has conflicting keys")
    if not ingredients:
        raise ValueError(f"{doc['recipeId']}: empty ingredient evidence")
    if not cached:
        with tempfile.NamedTemporaryFile(mode="w", dir=cache, delete=False) as out:
            json.dump(result, out, ensure_ascii=False)
        os.replace(out.name, path)
    doc.update(normalizationVersion=VERSION, ingredientEvidence=ingredients, stepIngredientEvidence=steps,
               ingredientKeys=sorted({p["key"] for p in ingredients}),
               stepIngredientKeys=sorted({p["key"] for p in steps}))
