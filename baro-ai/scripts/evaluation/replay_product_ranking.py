"""저장된 상품 검색 순위를 재현하고 명시한 품목을 우선할 때 상위 5개를 비교한다."""
import csv
import json
from collections import Counter

from evaluate_hybrid import DATA, fuse, load_labels
from verify_snapshot import CATALOG


def prioritize_item(query, ranking, names, items):
    terms = items.intersection(query.split())
    if not terms:
        return ranking
    # 판매명에 품목이 포함된 그룹과 나머지 그룹 안에서는 결합 순위를 유지한다.
    return sorted(ranking, key=lambda pid: not any(term in names[pid] for term in terms))


def compare(query, saved, names, items):
    keyword = saved["keywordRanks"]
    vector = saved["vectorRanks"]
    hybrid = fuse([{"productId": pid} for pid in keyword], [{"productId": pid} for pid in vector])
    if hybrid != saved["expectedRrf"]:
        raise ValueError(f"{query} 결합 순위 불일치")
    for trial in saved["trials"]:
        if trial["keyword"] != keyword[:5] or trial["hybrid"] != hybrid[:5] or trial["vector"] != vector[:5]:
            raise ValueError(f"{query} 저장 응답 불일치")
    if not set(hybrid) <= names.keys():
        raise ValueError(f"{query} 후보 상품명 누락")
    return {"키워드": keyword[:5], "결합": hybrid[:5],
            "품목 우선": prioritize_item(query, hybrid, names, items)[:5]}


def main():
    saved = json.loads((DATA / "mackerel-hybrid-api.json").read_text(encoding="utf-8"))
    names, items = {}, set()
    with CATALOG.open(encoding="utf-8-sig", newline="") as source:
        for row in csv.DictReader(source):
            names[row["상품ID"]] = row["판매상품명"]
            items.add(row["품목"])
    if len(names) != saved["snapshot"]["catalogRows"]:
        raise ValueError("저장 시점과 카탈로그 상품 수가 다릅니다.")

    rankings = {q: compare(q, data, names, items) for q, data in saved["queries"].items()}
    labels = load_labels()
    for query, groups in rankings.items():
        print(query)
        for method, ids in groups.items():
            grades = [labels.get((query, pid), "미평가") for pid in ids]
            print(method, dict(Counter(grades)), [names[pid] for pid in ids])


if __name__ == "__main__":
    main()
