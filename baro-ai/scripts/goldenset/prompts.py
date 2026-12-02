"""골든셋 두 팔(Before/After)의 프롬프트와 OpenAI 응답 스키마.

Before = RAG 전환 전 자유 생성 프롬프트와 응답 스키마를 옮긴 것이다.
  출처: recommend/infrastructure/llm/RecipeCandidateGenerator.buildRecipeCandidateTemplate
       recommend/infrastructure/llm/RecipeCandidateDraft (필드 8개)
  기준선이 목적이므로 문장 하나도 고치지 않는다. Java 쪽이 바뀌면 여기도 같은 턴에 맞춘다.

After = docs/specs/cart-recipe/recipe-quality-redesign.md "새 프롬프트 초안"(Approved).
  같은 OpenAI 모델로 과거의 두 프롬프트 조건을 다시 비교한다.
"""

# BeanOutputConverter가 만드는 스키마를 그대로 흉내낸다 — 모든 필드가 required다.
# 필드를 하나라도 빼면 Before 팔이 현행과 다른 조건이 되어 기준선으로 못 쓴다.
_STR = {"type": "string"}
_STR_LIST = {"type": "array", "items": {"type": "string"}}

BEFORE_DRAFT_FIELDS = [
    ("cookingMethod", {"type": "string", "enum": ["ONE_POT", "STIR_FRY", "NO_COOK", "OVEN_BAKE"]}),
    ("difficulty", {"type": "string", "enum": ["EASY", "NORMAL", "CHALLENGE"]}),
    ("mealType", {"type": "string", "enum": ["MAIN", "SIDE", "SOUP"]}),
    ("recipeName", _STR),
    ("recipeIngredientsCore", _STR_LIST),
    ("recipeIngredientsExtra", _STR_LIST),
    ("instructions", _STR),
    ("staplesAssumed", {"type": "boolean"}),
]

# 재설계 후 남는 3개 (recipe-quality-redesign.md "데이터 모델")
AFTER_DRAFT_FIELDS = [
    ("recipeName", _STR),
    ("recipeIngredientsCore", _STR_LIST),
    ("instructions", _STR),
]


def _schema(fields):
    """후보 배열을 감싸는 최상위 스키마를 만든다 (RecipeCandidateDrafts에 대응)."""
    draft = {
        "type": "object", "additionalProperties": False,
        "properties": {name: spec for name, spec in fields},
        "required": [name for name, _ in fields],
    }
    return {
        "type": "object", "additionalProperties": False,
        "properties": {"candidates": {"type": "array", "items": draft}},
        "required": ["candidates"],
    }


BEFORE_SCHEMA = _schema(BEFORE_DRAFT_FIELDS)
AFTER_SCHEMA = _schema(AFTER_DRAFT_FIELDS)


BEFORE_TEMPLATE = """당신은 '집밥 레시피 추천 AI'입니다.
아래 '보유 재료'를 활용하여 만들 수 있는 실제 요리 레시피 3가지를 추천합니다.

<보유 재료(ownedIngredients)>
{ownedIngredients}

<정책>
- 기본 양념(물, 소금, 후추, 식용유, 설탕, 식초, 간장 등)은 사용자가 이미 보유하고 있다고 가정합니다.
- 따라서 기본 양념은 'recipeIngredientsCore'나 'recipeIngredientsExtra' 목록에 포함시키지 마세요.

<재료 조합 가이드>
- '보유 재료'들이 서로 잘 어울리지 않는 경우, 모든 재료를 한 번에 사용하려고 하지 마세요.
- 대신, '보유 재료'의 일부만 사용하여 현실적이고 맛있는 요리를 만드세요.
- 예시: '보유 재료'가 ["사과", "계란"]일 때, "사과 계란 찌개" 같은 이상한 요리 대신 "애플파이"(사과 사용)나 "계란찜"(계란 사용)을 제안하는 것이 훨씬 좋습니다.
- 핵심은 '억지 조합'이 아닌 '현실적인 요리'를 추천하는 것입니다.

<후보 생성 규칙>
- 판매 기회를 고려하여, 완벽한 재료가 아닌 '적절히 부족한' 레시피를 우선 생성하세요.
- 'recipeIngredientsCore' 재료의 30-50% 정도는 '보유 재료'에 없는 새로운 재료로 구성하여, 사용자에게 추가 구매를 자연스럽게 유도하세요.
- 반드시 3개의 독립적인 레시피 후보를 생성해야 합니다.
- 각 레시피는 한식, 양식, 중식, 일식 등 다양한 스타일을 가져야 합니다.
- cookingMethod/difficulty/mealType 조합은 후보마다 달라야 합니다.
- 각 후보 레시피는 '보유 재료' 중 최소 1개는 반드시 활용해야 합니다.
- 'recipeIngredientsCore'에는 해당 요리의 정체성을 나타내는 가장 중요한 재료들을 3~5개 선정하세요.
- 'recipeIngredientsExtra'에는 있으면 요리의 풍미를 더하지만 필수적이지는 않은 재료들을 1~3개 선정하세요.
- 억지스러운 재료 조합을 피하고, 실제로 사람들이 즐겨 만드는 일반적인 요리를 제안해야 합니다.
- 재료명은 일반적인 한 단어 명사(예: "돼지고기", "김치", "양파")로 통일하세요. '보유 재료'에 있는 이름에 얽매일 필요 없습니다.

<현실성 검증>
- 제안하는 레시피(recipeName)가 실제로 존재하는 요리인지 반드시 확인하세요.
- 재료 조합이 현실적인지 확인하세요. (예: '삼겹살'과 '양파'는 볶음 요리에 잘 어울리지만, '삼겹살'과 '사과'로 찌개를 만드는 것은 비현실적입니다.)

<출력 필드 정의>
- cookingMethod: 조리 방식 ("ONE_POT", "STIR_FRY", "NO_COOK", "OVEN_BAKE")
- difficulty: 난이도 ("EASY", "NORMAL", "CHALLENGE")
- mealType: 식사 유형 ("MAIN", "SIDE", "SOUP")
- recipeName: 요리 이름 (예: "돼지고기 김치찌개")
- recipeIngredientsCore: 요리의 정체성을 결정하는 핵심 재료 (3~5개).
- recipeIngredientsExtra: 있으면 더 좋은 추가 재료 (1~3개).
- instructions: 3~6 단계의 간단한 조리법.
- staplesAssumed: 기본 양념을 가정했는지 여부 (항상 true로 설정).
"""


AFTER_TEMPLATE = """당신은 '집밥 레시피 추천 AI'입니다.
아래 '보유 재료'로 만들 수 있는 실제 요리 레시피 1가지를 추천합니다.

<보유 재료>
{ownedIngredients}

<지켜야 할 것>
1. 실제로 사람들이 만들어 먹는 요리만 추천합니다. 없는 요리를 지어내지 마세요.
   보유 재료가 서로 어울리지 않으면 전부 쓰려 하지 말고 일부만 쓰세요.
   예: ["시금치", "땅콩"]이면 "시금치 땅콩 찌개"가 아니라 "시금치나물"이나 "땅콩조림"입니다.
2. 보유 재료 중 최소 1개는 반드시 씁니다.
3. 부족한 핵심 재료가 최소 1개는 반드시 있어야 합니다. 사용자가 추가로 살 재료를
   제안하기 위해서입니다. 보유 재료만으로 완성되는 요리라면 그 요리 대신, 보유 재료를
   살리면서 한두 가지가 더 필요한 요리를 고르세요.
   예: ["쌀", "보리"]면 "보리밥"이 아니라 "콩보리밥"이나 "보리비빔밥"입니다.
   다만 개수를 맞추려고 어울리지 않는 재료를 넣지는 마세요.
4. 이 서비스는 신선 농산물·축산물만 팝니다: 과일, 채소, 곡류·잡곡, 버섯·특용작물, 견과류,
   계란·육류·유제품. 그 밖의 것 — 양념·장류·기름·가루·조미료(물·소금·후추·식용유·설탕·식초·
   간장·고추장·고춧가루·참기름 등), 수산물·건어물, 두부·김치·면·빵 같은 가공식품 — 은 팔지
   않으므로 핵심 재료 목록에 넣지 않고, 필요하면 조리법 안에서만 언급합니다.
   부족한 핵심 재료(규칙 3)는 반드시 위 판매 품목 안에서 고릅니다.
5. 재료명은 일반적인 한 단어 명사로 씁니다. 예: "돼지고기", "김치", "양파"

<출력 값>
- recipeName: 요리 이름
- recipeIngredientsCore: 요리의 정체성을 정하는 핵심 재료 3~5개
- instructions: 3~6단계 조리법
"""


# 2026-09-09 규칙 4 교체 전 프롬프트를 재현하는 팔이다. 그때 규칙 4는 기본 양념 7개만 나열했고, 부족 재료의
# 약 3할이 팔지 않는 종류(양념·장류·수산물·가공식품)로 나와 상품 카드가 빠졌다(audits/cart-recipe/008 §2).
# 사용자 결정으로 "판매 카테고리(농산물·축산물 6종, 지역 특산물 제외) 밖은 팔지 않는다"를 프롬프트에 직접 적었다 — 카테고리
# SSOT는 scripts/init-db/02-init-categories.sql. Level 1의 "지역 특산물"은 해석이 미정이라 일부러 나열하지 않았다.
# 이 팔이 그 교체의 기준선이다(측정: audits/cart-recipe/009).
_CATEGORY_RULE_NEW = """4. 이 서비스는 신선 농산물·축산물만 팝니다: 과일, 채소, 곡류·잡곡, 버섯·특용작물, 견과류,
   계란·육류·유제품. 그 밖의 것 — 양념·장류·기름·가루·조미료(물·소금·후추·식용유·설탕·식초·
   간장·고추장·고춧가루·참기름 등), 수산물·건어물, 두부·김치·면·빵 같은 가공식품 — 은 팔지
   않으므로 핵심 재료 목록에 넣지 않고, 필요하면 조리법 안에서만 언급합니다.
   부족한 핵심 재료(규칙 3)는 반드시 위 판매 품목 안에서 고릅니다."""
_CATEGORY_RULE_OLD = """4. 기본 양념(물·소금·후추·식용유·설탕·식초·간장 등)은 이미 있다고 가정하고
   재료 목록에 넣지 않습니다."""

if _CATEGORY_RULE_NEW not in AFTER_TEMPLATE:
    raise AssertionError("AFTER_TEMPLATE의 규칙 4가 바뀌었다. _CATEGORY_RULE_NEW를 맞춰야 한다")
NO_CATEGORY_RULE_TEMPLATE = AFTER_TEMPLATE.replace(_CATEGORY_RULE_NEW, _CATEGORY_RULE_OLD)


# 후속 라운드(specs/cart-recipe/pantry-staples-and-catalog-coverage.md 갈래 A) 측정용 — 2026-09-06에 기각됐다.
# 당시 기준선이던 규칙 4(기본 양념 7개)에서 목록만 넓힌 팔이라, 지금의 AFTER_TEMPLATE이 아니라
# NO_CATEGORY_RULE_TEMPLATE에서 치환해 그때의 비교 조건을 유지한다.
_PANTRY_NEW_RULE = """4. 기본 양념은 이미 있다고 가정하고 재료 목록에 넣지 않습니다.
   기본 양념: 물·소금·후추·식용유·설탕·식초·간장·된장·고추장·고춧가루·참기름·들기름·
   마늘·다진마늘·액젓"""
PANTRY_TEMPLATE = NO_CATEGORY_RULE_TEMPLATE.replace(_CATEGORY_RULE_OLD, _PANTRY_NEW_RULE)


# 2026-09-07 이전 프롬프트를 재현하는 팔이다. 그때 규칙 1의 예시는 ["사과", "계란"] → "애플파이"였는데,
# 과일은 recipe-recommend.yml의 제외 규칙(AGRI_FRUIT* 4종)에 걸려 보유 재료로 들어올 수 없다 —
# 일어날 수 없는 상황을 예시로 가르치고 있었다. 예시만 파는 카테고리로 바꿨고(감사 cart-recipe/007 A-1),
# 그 교체가 품질을 움직이지 않았다는 비교를 다시 돌릴 수 있게 옛 문구를 이 팔로 남긴다.
_FRUIT_EXAMPLE_NEW_RULE = """   예: ["사과", "계란"]이면 "사과 계란 찌개"가 아니라 "애플파이"나 "계란찜"입니다."""
_FRUIT_EXAMPLE_OLD_RULE = """   예: ["시금치", "땅콩"]이면 "시금치 땅콩 찌개"가 아니라 "시금치나물"이나 "땅콩조림"입니다."""

if _FRUIT_EXAMPLE_OLD_RULE not in AFTER_TEMPLATE:
    raise AssertionError("AFTER_TEMPLATE의 규칙 1 예시가 바뀌었다. _FRUIT_EXAMPLE_OLD_RULE을 맞춰야 한다")
FRUIT_EXAMPLE_TEMPLATE = AFTER_TEMPLATE.replace(_FRUIT_EXAMPLE_OLD_RULE, _FRUIT_EXAMPLE_NEW_RULE)


# 2026-09-09 감사 후속 측정(full-module 감사 B1 / P2-11)용.
# 규칙 3은 "부족한 핵심 재료가 최소 1개는 반드시 있어야 한다"고 요구한다. 그 이유가 프롬프트에
# 그대로 적혀 있다 — "사용자가 추가로 살 재료를 제안하기 위해서". 즉 사용자에게 가장 알맞은 요리가
# 아니라 **상품을 팔 수 있는 요리**를 고르도록 모델을 밀고 있다.
#
# 이 팔은 그 강제를 뺀다. 대신 "억지로 만들지 말라"는 원래 의도만 남겨, 규칙이 없을 때 무슨 일이
# 일어나는지 본다. 재는 것은 두 가지다.
#   (1) 부족 재료가 실제로 0에 수렴하는가 — 그렇다면 규칙은 자기 목적을 달성하고 있었다는 뜻이다
#   (2) 요리 품질(합격률·보유 재료 사용률)이 올라가는가 — 올라간다면 그 판매 유도가 품질을 대가로
#       치르고 있었다는 뜻이다
# 나머지 문장은 한 글자도 바꾸지 않는다. 두 팔의 차이가 규칙 3뿐임이 코드로 보장되도록 치환으로 만든다.
_NO_SALES_OLD_RULE = """3. 부족한 핵심 재료가 최소 1개는 반드시 있어야 합니다. 사용자가 추가로 살 재료를
   제안하기 위해서입니다. 보유 재료만으로 완성되는 요리라면 그 요리 대신, 보유 재료를
   살리면서 한두 가지가 더 필요한 요리를 고르세요.
   예: ["쌀", "보리"]면 "보리밥"이 아니라 "콩보리밥"이나 "보리비빔밥"입니다.
   다만 개수를 맞추려고 어울리지 않는 재료를 넣지는 마세요."""
_NO_SALES_NEW_RULE = """3. 보유 재료만으로 완성되는 요리여도 괜찮습니다. 재료가 더 필요하면 필요한 대로 쓰되,
   요리를 고를 때 재료를 더 사게 만들려고 애쓰지는 마세요."""

if _NO_SALES_OLD_RULE not in AFTER_TEMPLATE:
    raise AssertionError("AFTER_TEMPLATE의 규칙 3이 바뀌었다. _NO_SALES_OLD_RULE을 맞춰야 한다")
NO_SALES_RULE_TEMPLATE = AFTER_TEMPLATE.replace(_NO_SALES_OLD_RULE, _NO_SALES_NEW_RULE)


ARMS = {
    "before": {"template": BEFORE_TEMPLATE, "schema": BEFORE_SCHEMA},
    "after": {"template": AFTER_TEMPLATE, "schema": AFTER_SCHEMA},
    "pantry": {"template": PANTRY_TEMPLATE, "schema": AFTER_SCHEMA},
    "fruit-example": {"template": FRUIT_EXAMPLE_TEMPLATE, "schema": AFTER_SCHEMA},
    "no-sales-rule": {"template": NO_SALES_RULE_TEMPLATE, "schema": AFTER_SCHEMA},
    "no-category-rule": {"template": NO_CATEGORY_RULE_TEMPLATE, "schema": AFTER_SCHEMA},
}


def build_prompt(arm: str, owned: list[str]) -> str:
    """보유 재료 목록을 Java와 같은 방식('- ' 접두 + 줄바꿈)으로 끼워 넣는다."""
    owned_text = "\n".join("- " + name for name in owned)
    return ARMS[arm]["template"].replace("{ownedIngredients}", owned_text)
