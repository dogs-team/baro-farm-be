"""벤치마크 스크립트 공통 — 표준 라이브러리만 쓴다(requests·numpy 없음).

로컬 Elasticsearch 주소는 환경변수 BENCH_ES_URL(기본 http://localhost:9200),
OpenAI 키는 OPENAI_API_KEY. 키 값은 절대 출력하지 않는다.
"""

import json
import math
import os
import random
import statistics
import time
import urllib.error
import urllib.request

ES_URL = os.environ.get("BENCH_ES_URL", "http://localhost:9200")
EMBED_MODEL = "text-embedding-3-small"
EMBED_DIMS = 768
DIMS = 1536


def http(method, url, body=None, headers=None, timeout=120):
    """JSON 요청 1회. (status, parsed_body, elapsed_seconds, response_bytes)를 돌려준다."""
    data = None
    hdrs = {"Content-Type": "application/json"}
    if headers:
        hdrs.update(headers)
    if body is not None:
        data = body.encode() if isinstance(body, str) else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method, headers=hdrs)
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            return resp.status, (json.loads(raw) if raw else None), time.perf_counter() - t0, len(raw)
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = raw.decode(errors="replace")
        return e.code, parsed, time.perf_counter() - t0, len(raw)


# 공통 HTTP 호출에 실험용 Elasticsearch 주소를 붙인다. 응답과 함께 시간·크기를 받는다.
def es(method, path, body=None, timeout=300):
    return http(method, ES_URL + path, body, timeout=timeout)


def openai_key():
    return os.environ["OPENAI_API_KEY"]


def embed_request(key, texts):
    payload = {"model": EMBED_MODEL, "input": texts, "dimensions": EMBED_DIMS}
    status, data, elapsed, size = http("POST", "https://api.openai.com/v1/embeddings", payload,
                                       headers={"Authorization": "Bearer " + key})
    if status != 200:
        return status, {}, elapsed, size
    items = sorted(data["data"], key=lambda item: item["index"])
    if (data["model"] != EMBED_MODEL or [item["index"] for item in items] != list(range(len(texts)))
            or any(len(item["embedding"]) != EMBED_DIMS for item in items)):
        raise ValueError("Unexpected OpenAI embedding result")
    return status, [item["embedding"] for item in items], elapsed, size


# 같은 난수 생성기로 길이가 1인 합성 벡터를 만들어 색인·조회 입력에 사용한다.
def random_unit_vector(rng, dims=DIMS):
    v = [rng.gauss(0, 1) for _ in range(dims)]
    n = math.sqrt(sum(x * x for x in v))
    return [x / n for x in v]


# 두 벡터의 코사인 유사도를 반환한다. 길이가 0인 벡터가 있으면 NaN이다.
def cosine(a, b):
    dot = sum(x * y for x, y in zip(a, b))
    na = math.sqrt(sum(x * x for x in a))
    nb = math.sqrt(sum(x * x for x in b))
    if na == 0 or nb == 0:
        return float("nan")
    return dot / (na * nb)


# 측정값에서 표본 수·백분위수·평균·최댓값을 구한다. 빈 표본의 통계값은 NaN이다.
def percentiles(values):
    s = sorted(values)
    # 정렬한 표본에서 지정한 분위수의 두 이웃 값을 선형 보간한다.
    def p(q):
        if not s:
            return float("nan")
        k = (len(s) - 1) * q
        f = math.floor(k)
        c = math.ceil(k)
        if f == c:
            return s[int(k)]
        return s[f] + (s[c] - s[f]) * (k - f)
    return {"n": len(s), "p50": p(0.5), "p95": p(0.95), "p99": p(0.99), "mean": statistics.fmean(s) if s else float("nan"), "max": s[-1] if s else float("nan")}


# 초 단위 측정값을 소수 둘째 자리의 밀리초로 바꾼다.
def ms(x):
    return round(x * 1000, 2)


# 측정 시각이 붙은 JSON 파일에 원자료를 쓰고 저장 경로를 반환한다.
def save_raw(name, payload, out_dir):
    os.makedirs(out_dir, exist_ok=True)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    path = os.path.join(out_dir, f"{name}-{stamp}.json")
    with open(path, "w") as f:
        json.dump(payload, f, ensure_ascii=False, indent=1)
    return path


# 같은 시드의 실험에서 같은 표본을 얻도록 독립된 난수 생성기를 만든다.
def seeded(seed=42):
    return random.Random(seed)
