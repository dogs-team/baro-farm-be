# 추천 평가의 기준과 검증 방법

저장한 응답을 검산하고 유료 평가를 시작할 때 입력과 실행본, 승인 한도를 확인하는 절차다.

## 실험 판단 기준

- 개선하려는 문제 한 가지와 가장 단순한 대안을 정한다. 변경 전후에 같은 입력을 사용한다. 특정 사례를 수정했다면 같은 원인의 새 입력과 정상 반례를 함께 검증한다. 이미 본 정답의 통과율만으로 일반화 여부를 판단하지 않는다.
- 표본 분할, 고유 요청 수, 반복 횟수, 측정 단계, 분자·분모, 실패·미판정 포함 여부와 자동·AI·사람 판정의 출처를 기록한다. 개발 실험과 통합 API 검증은 별도로 보고한다. 로컬 결과로 실제 사용자 만족이나 구매율을 추정하지 않는다.
- 기술 선택마다 실험 결과와 사전 기준 충족 여부, 추천 후보, 현재 서비스 기본값, 통합 검증 범위를 구분한다. 추천을 바꾼 경우 새로운 근거나 변경된 전제를 명시한다.

## 로컬 검사와 설치

저장소 루트에서 새 작업 환경에 한 번 등록한다. 같은 이름의 링크가 이미 있으면 대상부터 확인하고 링크 생성은 건너뛴다. 설치기는 기본 Git 훅 경로에서 기존 셸 훅을 보존한다. 별도로 관리하는 훅은 설치기가 변경하지 않으므로 기존 절차에 `sh baro-ai/scripts/evaluation/check-golden-staged.sh`의 실패를 전달하도록 연결한다.

```bash
mkdir -p .agents/skills
ln -s ../../baro-ai/scripts/evaluation/skills/local-evaluate-recommendation .agents/skills/local-evaluate-recommendation
python3 baro-ai/scripts/evaluation/install-golden-hook.py
```

다음 Codex 세션에서 `$evaluate-recommendation`으로 [추천 평가 절차](../skills/local-evaluate-recommendation/SKILL.md)를 시작할 수 있다. 커밋 전에는 v3 JSON이나 Phase 6·통합 결과 JSON을 변경한 경우에만 커밋 대상 자료를 검사한다. 수동 검사는 현재 작업 파일을 사용한다. 성과표의 변경은 별도로 검산한다. 아래부터는 `baro-ai/scripts/evaluation`에서 실행한다.

```bash
python3 -m cart_recipe.integrity
```

`unjudged`는 비교 항목 중 제안 등급이 비어 있는 수다. 사람 검토 완료 여부는 별도로 본다. 실제 모델 실행에는 단일 요청 `POST` API와 호환되는 baro-ai 실행 파일, 쇼핑 API와 로컬 카탈로그가 필요하다. 오프라인 검증에는 이 서비스들이 필요 없다.

## 유료 실행 범위

통합 평가 계획에는 앱 실행 파일과 `EvaluationApp.java`의 내용 지문을 포함한다. 실행 직전에 둘을 임시 폴더에 복사해 승인한 지문과 비교하고 그 사본만 사용한다. 내용이 달라지면 시작하지 않는다. 기존 승인 파일을 다시 쓰지 말고 새 계획으로 승인을 받는다.

같은 요청의 같은 단계에서 모델을 여러 번 호출하면 실제 시도 순서대로 로그의 사용량을 연결한다. 시도와 로그 수가 다르면 해당 단계의 비용은 미확인으로 남긴다. 확인된 비용 합계에 미확인 금액은 포함되지 않는다.

먼저 사용자와 전송 자료, 표본, 반복 수, 호출 한도와 확인 비용 중단선을 합의한다. 아래 예시는 통합 평가기(`integrated_live`)가 있는 환경에서 현재 빌드와 잠근 자료로 실행 범위와 입력 지문만 출력한다. 모델 호출은 없다. `both`는 개발 60건과 최종 30건, `final`은 최종 30건이다. 각 문장을 두 번 사용한다.

```bash
python3 -m cart_recipe.integrated_live --plan both --run trial01
```

실제 승인 후 `baro-ai/.evaluation-local/approval.json`에 해당 실행만의 값을 넣는다. 아래 양식은 그대로 실행할 수 없도록 한도를 0으로 설정했다. 키와 원문은 넣지 않는다.

```json
{"id":"고유한 영숫자 ID","scope":"출력한 scope","inputs":"출력한 inputs","maxCalls":0,"stopUSD":0}
```

`BARO_EVAL_APPROVAL`에 이 파일의 절대 경로를 지정한다. 개발용 키를 설정하고 위와 같은 실행 이름으로 `python3 -m cart_recipe.integrated_live --paid both --run trial01`을 실행하면 **실제 비용이 발생한다**. 기존 실행 폴더는 덮어쓰지 않는다. 계획 출력이 없는 이전 평가기는 승인 파일 환경 변수를 해제한 상태에서 승인 검사 오류의 scope와 inputs를 확인한다. 로컬 환경 준비나 계획 파일 생성이 먼저 일어날 수 있다.

- 승인 파일은 운영자가 합의를 옮겨 적는 실수 방지 장치다. 사용자 승인 자체를 인증하지 않는다. 단계별로 실행을 나눌 때는 합계가 승인 범위를 넘지 않게 배분한다.
- 실행별 기록은 `baro-ai/.evaluation-local/paid-ledger`에 남는다. 같은 ID는 중단 후에도 다시 쓸 수 없다. 재시작 전에 전송 대기 기록과 미확인 비용을 대조한다.
- 한 묶음의 최대 호출 수가 잔여 횟수를 초과하거나 확인 비용이 중단선에 도달하면 다음 묶음을 차단한다. 마지막 묶음 비용과 응답이 끊긴 호출 때문에 실제 청구액이 중단선을 넘을 수 있다. 평가기 자체 한도도 적용된다.

## 성과표 검산

[성과표](../../../docs/reports/cart-recipe-metrics.md)는 로컬 HTTP 두 실행을 대조하는 고정 양식이다. 아래 첫 명령은 표와 재계산 결과를 비교하고 둘째 명령은 검토할 새 표를 출력한다. 파일을 자동으로 덮어쓰지 않는다.

```bash
python3 -m cart_recipe.metrics
python3 -m cart_recipe.metrics --print
```

[검산 자료](../../../data/cart-recipe/results/http-metrics.json)에는 초기 실행 120건과 통합 실행 180건의 사례 번호, 회차, 입력 지문, 성공 및 구매 카드 여부, HTTP 시간, 시도한 호출별 비용만 보관한다. 장바구니와 요청은 한 지문으로 묶는다. 원문과 모델 응답은 포함하지 않는다. 커밋 전에는 성과표나 검산 자료가 바뀌면 Git에 올린 두 파일을 함께 검사한다.

로컬 원본이 없어도 검산할 수 있다. 원본까지 대조하려면 `baro-ai/build/reports/cart-recipe`에 초기 실행 `v3live03`과 통합 실행 `integrated-live`의 완료 기록 및 원본 JSON이 있어야 한다. 아래 명령은 모델을 호출하지 않는다.

```bash
python3 -m cart_recipe.metrics --verify-raw
python3 -m cart_recipe.metrics --export > /tmp/baro-http-metrics.json
```

첫 명령은 원본의 지문과 재추출한 자료를 모두 대조한다. 둘째 명령은 검토용 JSON을 출력한다. 원본이 없으면 두 명령은 실패한다. 자료를 새로 반영할 때는 변경된 입력과 지표를 검토하고 성과표와 함께 갱신한다.

- 두 실행의 개발 요청 60문장 × 2회는 사례 ID·반복 번호·장바구니·요청이 일치해야 한다. 최종 30문장 × 2회는 별도 표본이다.
- 전체 기준은 실패를 포함한다. 성공 쌍은 양쪽 HTTP 200과 추천 성공, 시도한 모든 모델 호출의 비용 확인을 요구한다. 미확인 요금은 별도로 센다. 시간은 HTTP 응답 기준이며 P95는 오름차순 95% 지점을 올림한 순번이다.
- 표의 실행 이름, 계산 값, 분모, 시간 범위, 비교 쌍의 지문과 문구가 달라지면 차이를 표시한다. 형식 변경도 검토 대상이다. 다른 실험의 측정 구간이 다르면 별도 표로 설명한다. 자유 형식의 이력서와 원문 충실도 같은 의미 판정은 검사 대상에 포함하지 않는다.

## 원본이 필요 없는 검사

```bash
python3 -m unittest cart_recipe.test_safeguards cart_recipe.test_metrics
```

가상 자료와 모의 응답을 사용한다. 실제 모델을 호출하지 않고 승인 누락과 호출 한도 초과를 검증한다.
