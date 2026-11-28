# 자유 생성 시기의 기본 양념과 카탈로그 실험

아래 두 가설은 2026년 9월 자유 생성 모델의 부족 재료 추천을 다룬다. 현재 추천은 원문 재료와 판매 상품을 대조한다. [현재 추천 계약](recipe-retrieval-evaluation.md)

## 갈래 A · 기본 양념

보유한다고 가정하는 양념을 프롬프트에서 7개에서 15개로 늘려도 구매 카드를 보여 줄 수 있는 추천의 비율은 개선되지 않았다. [당시 프롬프트](https://github.com/dogs-team/baro-farm-be/blob/d6ac4a37f72e08a3fa3f00865ad1f261ab9dce05/baro-ai/scripts/evaluation/goldenset/prompts.py) · [실험 결과](../../audits/cart-recipe/003-pantry-staples-and-variants.md)

## 갈래 B · 판매 품목

추천 42건 중 기존 카테고리로는 부족 재료를 살 수 있는 종류가 하나도 없는 경우가 22건이었다. 당시 추가를 검토한 김치·두부·장류까지 포함하자 4건이었다. 이 계산은 9월의 카테고리 범위를 사용했다. [당시 분류 도구](https://github.com/dogs-team/baro-farm-be/blob/d6ac4a37f72e08a3fa3f00865ad1f261ab9dce05/baro-ai/scripts/evaluation/goldenset/classify_missing.py) · [재계산과 한계](../../audits/cart-recipe/008-open-problems-handoff.md)

### 당시 열어 둔 분류 질문

9월 원자료를 재채점할 때 읽는 항목이다.

| 항목 | 당시 상태 | 측정 당시 처리 |
|---|---|---|
| 지역 특산물 | [미정] | 가공품을 포함할지 정해지지 않아 판매 가능 카테고리 계산에서 뺐다. |
| 참깨 | [미정] | 당시 카테고리 트리에서 판매할 칸을 확인할 수 없었다. |
| 버터·밀가루·치즈 | [미정] | 애플파이·감자채전의 부족 재료였으나 당시 판매 범위가 정해지지 않았다. |

9월 9일에는 측정 기준을 손으로 작성한 재료 목록에서 카테고리 트리로 변경했다. 그 시점에도 지역 특산물과 참깨의 소속은 [미정]으로 기록했다.
