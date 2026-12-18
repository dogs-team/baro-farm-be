# 장바구니 레시피 평가 실행

전체 장바구니 요청을 재생하고 저장된 결과를 채점하는 방법을 설명한다.

[설치와 평가 기준](safeguards.md)

## 어떤 파일부터 볼까

아래 명령은 `baro-ai/scripts/evaluation`에서 실행한다. 저장된 성과표만 확인할 때는 첫 번째 명령으로 충분하다.

| 목적 | 시작점 |
|---|---|
| 저장한 응답으로 성과표 검산 | `python3 -m cart_recipe.metrics`는 모델을 호출하지 않고 [성과표](../../../docs/reports/cart-recipe-metrics.md)와 계산 결과를 비교한다. |
| 저장한 통합 추천 결과 재채점 | [통합 추천 API와 실제 모델 검증](#통합-추천-api와-실제-모델-검증)에서 `python3 -m cart_recipe.integrated_score --score`에 필요한 자료를 확인한다. |
| 검색 순위 검증 | [통합 후 검색 검증](#통합-후-검색-검증)에서 로컬 검색 환경과 입력 자료를 확인한다. |
| 이전 실험 재현 | 아래 단계별 명령에서 당시 입력과 실행 조건을 확인한다. 실제 모델을 호출하는 명령은 비용이 발생한다. |

단계 번호가 붙은 파일 중 일부는 지금도 사용한다. [통합 채점기](integrated_score.py)는 [2단계](phase2_score.py)의 조건 채점과 [6단계](phase6_score.py)의 평가표 생성 코드를 함께 쓴다. [6단계 실행기](phase6.py)는 실험에 쓴 파일의 이름과 해시를 기록한다. 파일을 옮기면 실행기가 정해진 경로에서 파일을 찾지 못할 수 있다.

## 전체 장바구니 평가 자료 v3

[분할과 채점 기준](../../../data/cart-recipe/golden/v3/README.md) · [측정 결과](../../../docs/audits/cart-recipe/023-full-cart-baseline.md)

로컬 쇼핑 앱과 데이터베이스, 원문 색인, 모듈 실행 파일과 같은 버전의 카탈로그가 필요하다. baro-ai/scripts/evaluation에서 사용하지 않은 영숫자 실행 이름으로 시작한다. 고정 응답으로 개발·경계만 재생한다. 임시 장바구니를 만들고 실행 후 정리한다.

```sh
python3 -m cart_recipe.phase2 v3next01
python3 -m cart_recipe.phase2_score v3next01
python3 -m cart_recipe.phase2_review v3next01
```

실행 결과는 baro-ai/build/reports/cart-recipe 아래 실행 이름별로 보관한다. 채점만 반복할 때는 두 번째 명령만 실행한다. 입력 해시·분할·인용·실행 완료 기록을 확인한 뒤 report.json을 쓴다. 최종 자료는 무결성만 확인하고 추천과 점수 계산에서 제외한다. 세 번째 명령은 기준을 논의할 부분 적합 사례를 review.html에 모은다. 순위와 점수를 숨기지만 표본 자체가 편향되어 있어 독립 성능 평가에는 쓰지 않는다. 저장한 의견은 자동으로 정답에 반영하지 않는다. 아래 구버전 명령과 섞어 쓰지 않는다.

### 실제 모델로 개발 기준선 측정

[로컬 실행 안내](../../local/README.md)에 따라 개발용 키를 현재 셸에만 설정한다. 아래 첫 명령은 외부로 요청을 보내고 비용이 발생한다. 실행 전 모델과 예산을 확인한다. 저장된 실행의 재채점은 두 번째 명령만 사용한다.

```sh
python3 -m cart_recipe.phase2 v3newlive --paid
python3 -m cart_recipe.phase2_score v3newlive
```

개발 60건을 각 2회 실행한다. 모의 응답의 장애 주입과 최종 30건은 제외한다. 실행 설정과 입력 해시, 카탈로그, 완료 기록 및 반복 누락을 확인한다. 응답이 없는 해석도 재현율 분모에 남긴다. 조건 일치는 필수·제외 두 집합만 비교한다. 시간 초과 등으로 토큰이 빠지면 확인 가능한 호출만 합산한다. 실행기가 사용하는 비용 계수는 추정치다. 누적 추정액 0.15달러에서 중지하는 검사는 실제 청구 상한을 보장하지 않는다.

## 모델과 지시문을 교차해 조건 추출 비교

실행 전 모듈 실행 파일, 로컬 카탈로그, 개발 입력, Java 21을 준비한다. [실험 기록](../../../docs/audits/cart-recipe/025-interpretation-experiment.md)의 측정 범위와 비용을 확인한다. 첫 명령만 유료다. 기존 실행을 채점하려면 두 번째 명령에서 해당 실행 이름을 사용한다.

```sh
python3 -m cart_recipe.interpret interpret02 --paid
python3 -m cart_recipe.interpret_score interpret02
```

개발용 입력 60건과 상품 색인의 재료명으로 발화를 구성한다. 네 조합을 동시에 한 번씩 보내고 순서를 순환하며 전체를 두 번 반복한다. 사용한 지시문, 스키마, 요청과 응답은 로컬 실행 폴더에 남는다. 평가 기준은 별도 채점 과정에서만 읽는다. 실행 파일이나 개선 지시문이 바뀌면 같은 버전을 복원한 후 재채점한다. 외부 오류 또는 비용 경계로 멈춘 실행은 완료로 간주하지 않는다.

## 5단계 최종 선택 비교

[실험 조건과 결과](../../../docs/audits/cart-recipe/031-choice.md)를 확인한다. 입력은 phase3.json과 phase4-full.json에서 고정한 개발용 후보와 interpret01의 B 응답이다. 실행 파일과 실제 선택 지시문을 준비한다. 기존 실행에서 유료 요청을 반복하지 않고 scripts/evaluation에서 아래 순서로 검증과 화면 생성만 다시 할 수 있다.

```sh
python3 -m cart_recipe.phase5_score
python3 -m cart_recipe.phase5_report
python3 -m cart_recipe.phase5_view
```

새 유료 실행은 별도 승인과 새 보관 위치가 필요하다. `python3 -m cart_recipe.phase5 --paid`는 실행 환경의 개발 키를 사용한다. 세 호출을 한 묶음으로 저장한다. 저장된 묶음은 건너뛰고 중단된 빈 파일은 자동 재시도하지 않는다. 제한 시간 초과에 따른 사용량 미확인은 무료로 간주하지 않는다.

### 5단계 후속 실험

[재료 판정 분리 결과](../../../docs/audits/cart-recipe/032-server-ingredients.md)를 참고한다. 기존 phase5lex/plan.json의 C 입력과 같은 카탈로그·모듈 실행 파일이 필요하다. scripts/evaluation에서 아래 명령은 저장한 응답으로만 Java 검증기와 상품 카드 생성을 재실행한다.

```sh
python3 -m cart_recipe.phase5d_score
python3 -m cart_recipe.phase5d_shop
python3 -m unittest discover -s cart_recipe -t .
```

결과는 build/reports/cart-recipe/phase5d 아래에 저장한다. report.json은 동일 요청별 선택·검증·상품 ID와 집계, products.json은 조건별 검증 결과와 구매 카드다. pairs는 본 비교, shopping은 추가 요청의 원문 선택, forms는 구매 조건 추출, confirm은 상품별 적합성 확인이다. 각 계획 파일과 번호별 원응답을 함께 보존한다.

유료 재실험은 새 승인과 새 폴더가 필요하다. 개발 키를 설정한 뒤 `python3 -m cart_recipe.phase5d --paid`가 끝나고 `python3 -m cart_recipe.phase5d_shop --paid`를 실행한다. 두 명령을 동시에 실행하지 않는다. 합계 최대 240회, 확인한 추정액 0.20달러 이상이면 다음 묶음을 시작하지 않는다. 한 번에 최대 두 건이 진행되므로 마지막 묶음 비용은 경계를 넘을 수 있다. 빈 파일과 오류를 자동으로 재시도하지 않는다.

### 구매 의도 통합 실험

[실험 결과와 비교 한계](../../../docs/audits/cart-recipe/033-purchase-intent.md)를 먼저 확인한다. scripts/evaluation에서 4단계 Kiwi 환경, 기존 모듈 실행 파일과 해석·검색·D 기록을 사용한다. 다음 명령은 저장한 응답을 재생한다.

```sh
../../build/phase4/env/bin/python3 -m cart_recipe.phase5e
../../build/phase4/env/bin/python3 -m cart_recipe.phase5e_shop
../../build/phase4/env/bin/python3 -m cart_recipe.phase5e_score
../../build/phase4/env/bin/python3 -m cart_recipe.phase5e_diagnose
python3 -m unittest discover -s cart_recipe -t .
```

build/reports/cart-recipe/phase5e 아래의 retrieval.json은 재검색 후보, checked.json은 검증 결과와 상품, report.json은 요청별 비교, diagnosis.json은 검색어만 바꾼 진단이다. 새 유료 실행에는 별도 승인과 새 보관 폴더가 필요하다. 처음 두 명령에만 순서대로 `--paid`를 붙인다. 동일 폴더에서 동시에 실행하지 않는다. 최대 280회이며 확인 비용이 0.20달러 이상이면 다음 묶음을 중단한다. 한 번에 최대 네 요청을 보내므로 마지막 묶음에서 초과할 수 있다.

## 4단계 Elasticsearch 비교

[선정 결과](../../../docs/audits/cart-recipe/034-elasticsearch.md)를 먼저 확인한다. 3단계 개발 기록과 기존 4단계 full 벡터·모델·카탈로그가 필요하다. 아래 첫 명령만 로컬 19200번 Elasticsearch에 새로운 실험 색인을 생성한다. 기존 별칭을 수정하거나 색인을 삭제하지 않는다. 재실행하면 로컬 run.json은 교체되므로 이전 결과를 보관하려면 먼저 별도 복사한다.

```sh
../../build/phase4/env/bin/python3 -m cart_recipe.phase4_es
python3 -m cart_recipe.phase4_es_score
python3 -c 'from cart_recipe.phase4_es_score import score; score()'
python3 -c 'from cart_recipe.phase4_es_score import score; score(True)'
```

결과는 build/reports/cart-recipe/phase4-es에 남는다. 두 번째 명령이 만든 blind 파일 세 개에는 요청, 원문, 식별 토큰만 들어 있다. data/cart-recipe/golden/phase4-es에 같은 이름으로 토큰별 등급을 저장한다. 세 번째 명령으로 방식을 선정한 뒤 extra 파일도 같은 방식으로 채점한다. 네 번째 명령에서 후보 수별 결과를 report.json에 기록한다. 채점 파일은 기존 실험에 포함되어 있다. 후보가 바뀌면 기존 점수 파일과 대조가 실패하므로 신규 후보를 독립 검토한다.

## 5단계 최종 비교

4단계 Elasticsearch 순위, 독립 평가 파일, interpret01의 해석 기록, phase5d의 이전 응답과 현재 모듈 실행 파일을 사용한다. scripts/evaluation에서 저장한 모델 응답을 다음 순서로 재생한다.

```sh
python3 -m cart_recipe.phase5_final --replay
python3 -m cart_recipe.phase5_final_score
python3 -m cart_recipe.phase5_grounding
python3 -m unittest discover -s cart_recipe -t .
```

build/reports/cart-recipe/phase5-final에 선택 계획과 응답, 검증된 재료·카드, 평가자에게 제시한 자료, 응답별 비교를 저장한다. 외부 호출은 새 승인과 새 폴더에서만 실행한다. 최초 선택은 phase5_final에 --paid 옵션을 주고 재생 후 phase5_grounding에 --paid를 준다. 개발용 키는 실행 환경에서 읽는다. 선택 114회와 심판 최대 120회, 합계 234회다. 확인한 추정 비용이 0.20달러에 도달하면 다음 묶음을 보내지 않는다. 한 묶음은 최대 4회다. 미완료 응답은 자동 재시도하지 않는다.

## 5단계 맞춤형 추천 이유

[비교 결과](../../../docs/audits/cart-recipe/036-personalized-reason.md)와 [가림 채점표](../../../data/cart-recipe/golden/phase5-reason/)를 함께 본다. 위 최종 비교의 로컬 입력, phase5-final/choices.json, 이번 phase5-reason/pairs.json과 57개 응답 묶음, 현재 모듈 실행 파일이 필요하다. 작업 디렉터리는 baro-ai/scripts/evaluation이다.

```sh
python3 -m cart_recipe.phase5_reason
python3 -m cart_recipe.phase5_reason_score
python3 -m unittest discover -s cart_recipe -t .
```

첫 명령은 기존 D 지시문과 입력 해시를 검사하고 저장한 응답을 Java 서비스에 재생한다. 응답 묶음이 없으면 계획만 출력한다. 두 번째 명령은 원문·요청·장바구니·답변·인용 번호로 만든 검토 토큰을 대조한 뒤 결과를 집계한다. build/reports/cart-recipe/phase5-reason의 score.json에는 판정 상세와 카드가, results.json에는 요약과 사례별 지표가 남는다. 입력이 바뀌면 이전 점수를 이식하지 않는다.

새 유료 실험은 별도 승인과 새 출력 위치가 있을 때만 첫 명령에 `--paid`를 추가한다. 이번에는 같은 모델에 두 지시문을 사용해 각각 114회, 총 228회와 0.15달러 한도를 적용했다. 한 번에 최대 4회씩 실행하고 실패 시 재시도하지 않는다. 가림 검토는 blind0~2.json을 나누어 요청하고 검토자가 작성한 marks0~2.json을 위 채점표 디렉터리에 보존한다. 채점 순서는 전체 근거, 인용 근거, 요청 부합, 선택 도움, 판정 사유다.

검토자 간 일치도는 cross0~2.json에 배정한 20건씩의 추가 판정을 crossmarks0~2.json으로 보존해 계산한다. 첫 판정은 유지한다. 예전 검토표로 재생하면 생성된 results.json과 보존한 결과가 일치해야 한다.

```sh
cmp ../../build/reports/cart-recipe/phase5-reason/results.json ../../data/cart-recipe/golden/phase5-reason/results.json
```

## 5단계 한 문장 제한 실험

[후속 비교 기록](../../../docs/audits/cart-recipe/037-brief-reason.md)에서 평가 기준을 확인한다. 앞선 맞춤형 비교와 같은 카탈로그·개발용 해석·격리 검색 순위, phase5-reason/pairs.json, 모듈 실행 파일이 필요하다. 모듈 실행 파일은 저장소 루트에서 `./gradlew :baro-ai:bootJar`로 준비한다.

baro-ai/scripts/evaluation에서 아래 명령을 실행한다. 첫 명령은 로컬에 저장된 114개 응답 묶음을 Java 검증기에 다시 넣는다. 묶음이 없으면 호출 계획만 생성한다. 두 번째 명령은 [세 검토자의 판정](../../../data/cart-recipe/golden/phase5-brief/)을 응답별로 연결해 비교한다. 마지막 명령은 이번에 보존한 사례별 결과와 재계산 결과의 차이를 검사한다.

```sh
python3 -m cart_recipe.phase5_brief
python3 -m cart_recipe.phase5_brief_score
python3 -m unittest discover -s cart_recipe -t .
cmp ../../build/reports/cart-recipe/phase5-brief/report.json ../../data/cart-recipe/golden/phase5-brief/report.json
```

- 실험 폴더는 build/reports/cart-recipe/phase5-brief다. triples.json에 입력 해시와 호출 순서, `triples-000.json`부터 시작하는 묶음별 파일에 원시 응답과 사용량, validated.json에 Java 검증과 카드 결과를 저장한다. 이 원본은 로컬에서 관리한다.
- blind.json은 요청·장바구니·원문별로 답변과 인용 번호를 묶은 가림 자료다. 각 검토자는 동일한 자료를 보고 검토 토큰별로 전체 근거, 인용 충분성, 선택 도움을 0 또는 1로 기록하고 판정 메모를 덧붙인다. marks0.json부터 marks2.json까지 세 파일을 보존한다. 자료가 달라지면 기존 점수를 재사용하지 않는다.
- 새 유료 실험에는 별도 승인과 분리한 결과 폴더가 필요하다. 유료 실행 옵션은 첫 명령의 `--paid`다. 개발용 키를 환경에서 읽으며 세 방식의 호출을 세 개씩 병렬 실행한다. 이번 한도는 342회와 확인 비용 0.15달러였다. 앞선 응답이 불완전하거나 예산에 도달하면 다음 묶음을 보내지 않는다.

답변의 상대 비교는 아래 명령으로 재생한다. 첫 명령은 세 방식이 같은 원문을 고른 묶음에서 답변 위치를 섞어 compare.json을 만든다. 두 번째 명령은 보존된 pick0~2.json을 읽어 결과를 집계한다. 외부 호출은 없다.

```sh
python3 -m cart_recipe.phase5_brief_preference
python3 -m cart_recipe.phase5_brief_preference --score
cmp ../../build/reports/cart-recipe/phase5-brief/preference.json ../../data/cart-recipe/golden/phase5-brief/preference.json
```

## 5단계 원문 직접 인용

[마지막 실험](../../../docs/audits/cart-recipe/038-direct-quote.md)은 개발용 원문과 해석, 격리 검색 순위, phase5-brief/triples.json의 기존 맞춤형 계획을 기준으로 한다. 저장소 루트에서 `./gradlew :baro-ai:bootJar`로 실행 파일을 만든다. baro-ai/scripts/evaluation에서 다음 명령을 실행한다.

```sh
python3 -m cart_recipe.phase5_quote
python3 -m cart_recipe.phase5_quote_score
python3 -m cart_recipe.phase5_quote_controls
python3 -m unittest discover -s cart_recipe -t .
cmp ../../build/reports/cart-recipe/phase5-quote/report.json ../../data/cart-recipe/golden/phase5-quote/report.json
cmp ../../build/reports/cart-recipe/phase5-quote/controls.json ../../data/cart-recipe/golden/phase5-quote/controls.json
```

첫 명령은 방식을 번갈아 배치하고 기존 맞춤형의 프롬프트와 스키마, 직접 인용의 후보 데이터가 이전 기록과 같은지 대조한다. build/reports/cart-recipe/phase5-quote에 저장한 pairs.json과 114개 응답 묶음이 있으면 로컬에서 Java 검증기를 거친다. 응답 묶음이 없다면 계획만 생성한다. 자료를 변경했다면 이전 채점표로 평가하지 않는다.

두 번째 명령은 [독립 검토자 판정](../../../data/cart-recipe/golden/phase5-quote/README.md)과 blind.json, mapping.json, validated.json을 연결한다. 세 번째 명령은 검증을 통과한 직접 인용 응답에 참조 오류와 사실 오류를 각각 주입한다. 두 명령 모두 외부 호출은 없다.

유료 실행 옵션은 첫 명령의 `--paid`다. 이번 실험의 최대 승인량은 228회와 확인 추정 비용 0.15달러였다. 개발용 키는 환경에서 읽는다. 한 묶음 두 호출 후 오류가 있거나 한도에 도달하면 중단하며 자동 재시도하지 않는다. 새 유료 실행은 별도 승인과 새 결과 폴더가 필요하다.

단계 번호 중복으로 탈락한 14건의 사후 분석은 아래 명령으로 별도 재생한다. 첫 명령이 동일 단계의 서로 다른 구절을 하나씩 검증해 supplement.json을 생성한다. 두 번째 명령은 extra0~2.json을 사용해 추가 14쌍의 독립 판정을 합산한다. 기본 실행 결과와 앞선 점수는 덮어쓰지 않는다.

```sh
python3 -m cart_recipe.phase5_quote_grouped
python3 -m cart_recipe.phase5_quote_grouped --score
cmp ../../build/reports/cart-recipe/phase5-quote/grouped.json ../../data/cart-recipe/golden/phase5-quote/grouped.json
```

## 6단계 최종 검증

2026-12-22에 승인한 최초 실행은 완료했다. [실험 설계](../../../docs/specs/cart-recipe/single-turn-recipe-phase6.md) · [결과와 결정](../../../docs/audits/cart-recipe/039-final-decision.md) · [보존한 요청별 판정](../../../data/cart-recipe/golden/phase6/result.json)

baro-ai/scripts/evaluation에서 저장한 응답을 재채점한다. 유료 호출은 없다.

```sh
python3 -m unittest discover -s cart_recipe -t .
python3 -m cart_recipe.phase6_score --score
python3 -m cart_recipe.phase6_view '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
```

- 최초 실행 명령은 `python3 -m cart_recipe.phase6 --paid`였다. 개발 키, 격리된 Elasticsearch와 스냅샷, 당시 실행 파일 및 2·3·4·5단계 저장본을 사용했다. 최종 요청은 재호출하지 않는다. 완료 후 덮어쓰기 방지를 추가해 실행기 파일 해시는 최초 실행 시점과 다르다. 당시 해시는 결과에 보존했다.
- 로컬 build/reports/cart-recipe에서 catalog.json과 phase6의 freeze.json, complete.json, rows.json, blind.json을 유지한다. 가림 자료는 최초에 `python3 -m cart_recipe.phase6_score`로 만들었다. 채점기는 현재 입력과 해시를 대조하고 원점수 marks0~2.json을 연결한다. report.json과 브라우저에서 열 수 있는 index.html을 만든다. 원본이 없는 환경에서는 보존한 판정과 집계표를 확인한다.
- 화면 회귀는 v3base01 개발 응답과 모의 장바구니를 별도 브라우저 프로필에 넣는다. 실제 쇼핑 서버에 쓰지 않는다.

## 통합 후 검색 검증

저장소 루트에서 `./gradlew :baro-ai:build`를 실행한 뒤 baro-ai/scripts/evaluation에서 다음을 실행한다. 신규 모델 호출과 색인 변경은 없다.

```sh
python3 -m cart_recipe.integrated_ranking
python3 -m cart_recipe.phase6_score --score
```

첫 명령은 [Java 검색 검증](RankingProbe.java)으로 로컬 19200번의 recipe 별칭에 개발 해석 120건을 읽기 전용으로 재생한다. 기존 catalog.json, phase3.json, phase4-es/run.json과 게시 색인이 필요하다. 결과는 build/reports/cart-recipe/integrated-ranking.json에 저장된다. 두 번째는 통합 이전의 저장 응답을 재채점한다.

이전 선택·구매 지시문을 재생하는 5단계 ChoiceProbe는 build/reports/cart-recipe/phase6/archive 안에 보존한 당시 실행 파일의 해시를 확인한다. 지금 빌드한 서비스로 과거 방식을 호출하지 않는다. 해당 로컬 보존본이 없으면 과거 실험은 저장된 보고서에서 확인한다.

## 통합 추천 API와 실제 모델 검증

[통합 측정 결과](../../../docs/audits/cart-recipe/040-integrated-live.md) · [요청별 판정과 원점수](../../../data/cart-recipe/golden/integrated-live/)

2026-12-22의 별도 승인으로 `baro-ai/scripts/evaluation`에서 `python3 -m cart_recipe.integrated_live --paid both`를 실행했다. 개발 키는 환경에서 읽는다. 최종 30건과 개발 60건을 각각 2회씩 순서대로 요청한다. 최대 360회와 사용량이 확인된 0.20달러가 한도다. 한 요청에 최대 두 번 호출하며 다음 요청 전에 잔여 한도를 점검한다. 기존 실행 폴더에는 다시 실행할 수 없다.

로컬 쇼핑 API와 DB, 19200번 포트에서 실행 중인 Elasticsearch, 통합한 실행 파일이 필요하다. 실행기는 임시 장바구니를 만들고 상품과 수량을 대조한 뒤 요청한다. 끝나면 해당 장바구니만 삭제한다. 원본은 build/reports/cart-recipe/integrated-live에 둔다. 제목·재료표·인용 문구는 반환된 응답으로 대조한다.

- `python3 -m cart_recipe.integrated_score --blind`로 최종 요청과 원문, 표시된 답변과 상품을 묶는다. 평가자 세 명이 각각 marks0.json부터 marks2.json까지 한 파일씩 작성했다. 값은 요리 점수, 답변별 근거 점수 문자열, 빈 비교 문자열, 상품별 적합도 점수 문자열 순서다.
- `python3 -m cart_recipe.integrated_score --inventory`는 로컬 쇼핑 API에서 표시된 상품을 다시 확인한다. 재고가 달라질 수 있으므로 재채점할 때는 저장한 products.json을 사용한다.
- `python3 -m cart_recipe.integrated_score --score`는 위 파일과 catalog.json, 기존 v3live03·4단계·6단계 결과로 다시 계산한다. 모델을 호출하지 않는다.
