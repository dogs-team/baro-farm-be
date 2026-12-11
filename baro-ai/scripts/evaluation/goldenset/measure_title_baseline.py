"""실제 도매 상품명과 판매자가 등록한 품목의 문자열 일치 건수를 센다.

python3 baro-ai/scripts/evaluation/goldenset/measure_title_baseline.py <원본 CSV>
외부 API를 사용하지 않는다. 품목 일치율은 요리 재료명 정확도가 아니다.
"""

import argparse
import csv
import hashlib
import json
import re
from collections import Counter
from pathlib import Path

SOURCE_HASH = "c3d8bb41500f4915d2172f9909ef4de5d1d57990ccfabe8635034ea1b8be2f09"
PILOT = Path(__file__).resolve().parents[3] / "docs/audits/cart-recipe/public-source-pilot-20261128.json"
# '감자 3kg'과 '양파15kg 5줄'처럼 상품명 끝의 수량·단위만 걷어낸다.
QUANTITY_SUFFIX = re.compile(
    r"(?:\s*\d+(?:\.\d+)?\s*(?:kg|g|㎏|그램|킬로그램|단|줄|개|망|봉|박스|팩|포기))+\s*$", re.I
)


# 판매명에서 수량 접미어와 슬래시 뒤 표기를 떼어 품목명 비교에 쓸 값을 만든다.
def strip_quantity_and_variety(title):
    return QUANTITY_SUFFIX.sub("", title).partition("/")[0].strip()


# 한 판매명과 원본 품목명에 여러 문자열 비교 기준을 적용한다.
def classify(title, item):
    title, item = title.strip(), item.strip()
    without_quantity = QUANTITY_SUFFIX.sub("", title).strip()
    return {
        "title_exact": title == item,
        "quantity_removed_exact": without_quantity == item,
        "quantity_removed_and_slash_prefix_exact": strip_quantity_and_variety(title) == item,
        "item_appears_in_title": item in title,
    }


# 판매명·품목 쌍 전체에서 비교 기준별 일치 건수를 센다.
def summarize(pairs):
    counts = Counter()
    for (title, item), weight in pairs.items():
        if not item.strip() or not title.strip():
            counts["excluded_empty"] += weight
            continue
        counts["compared"] += weight
        for name, matched in classify(title, item).items():
            counts[name] += weight * int(matched)
    return dict(sorted(counts.items()))


# 도매 품목명이 레시피 자료와 얼마나 겹치는지 확인한다.
def recipe_overlap(pilot):
    probe = pilot["recipe_overlap_probe"]
    ingredients = {rid: set(terms) for rid, terms in probe["core_terms_by_recipe"].items()}
    products = {row["row"]: row for row in pilot["wholesale"]["examples"]}
    result = []
    for ids in probe["basket_source_rows"]:
        basket = [products[i] for i in ids]
        titles = [row["title"].strip() for row in basket]
        arms = {
            "raw_title": titles,
            "quantity_and_slash": [strip_quantity_and_variety(title) for title in titles],
            "listed_item": [row["listed_item"] for row in basket],
        }
        candidates = {
            arm: [rid for rid, terms in ingredients.items() if terms.intersection(keys)]
            for arm, keys in arms.items()
        }
        result.append({"basket_source_rows": ids, "candidate_ids": candidates})
    return result


# 도매 원본 또는 파일럿 데이터를 읽어 재료명을 문자열로 식별하는 기준선 결과를 출력한다.
def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv_file", type=Path)
    parser.add_argument("--recipe-probe", action="store_true", help="개발 장바구니별 후보를 출력한다.")
    args = parser.parse_args()
    if hashlib.sha256(args.csv_file.read_bytes()).hexdigest() != SOURCE_HASH:
        parser.error("기록한 공개 원본의 SHA-256과 다릅니다.")
    pilot = json.loads(PILOT.read_text(encoding="utf-8"))
    if args.recipe_probe:
        print(json.dumps(recipe_overlap(pilot), ensure_ascii=False, indent=2))
        return
    with args.csv_file.open(encoding="cp949", newline="") as data:
        pairs = Counter((row["판매상품명"], row["품목"]) for row in csv.DictReader(data))
    examples = pilot["wholesale"]["examples"]
    pilot_pairs = Counter((row["title"], row["listed_item"]) for row in examples)
    result = {
        "source_rows": summarize(pairs),
        "distinct_title_item_pairs": summarize(dict.fromkeys(pairs, 1)),
        "development_examples": summarize(pilot_pairs),
    }
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
