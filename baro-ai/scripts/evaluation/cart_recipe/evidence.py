"""저장된 평가 자료를 읽고, 입력 파일 변경과 표본 중복을 확인한다."""
from hashlib import sha256
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
RUNS = ROOT / 'build/reports/cart-recipe'
SET = ROOT / 'data/cart-recipe/golden/v3'


def digest(value):
    """객체의 키 순서가 달라도 같은 JSON 값이면 같은 해시를 만든다."""
    data = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'))
    return sha256(data.encode()).hexdigest()


def read(path):
    return json.loads(path.read_bytes())


def check_digest(expected, content):
    if sha256(content).hexdigest() != expected:
        raise ValueError('digest mismatch')


def load(name):
    """평가 입력 파일이 lock.json에 기록한 원본과 일치할 때만 읽어 반환한다."""
    path = SET / (name + '.json')
    raw = path.read_bytes()
    expected_hash = read(SET / 'lock.json')['sha256'][path.name]

    # JSON으로 변환하면 공백 변경을 놓치므로 파일의 원본 바이트를 비교한다.
    check_digest(expected_hash, raw)
    return json.loads(raw)


def _split_keys(cases):
    # 그룹명과 상품 ID처럼 종류가 다른 값은 문자열이 같아도 중복이 아니다.
    for case in cases:
        yield 'group', case['group']
        yield 'id', case['caseId']
        for product in case['cart']:
            yield 'product', product['productId']

        query = case['body'].get('query')
        if query:
            yield 'query', ''.join(query.split())


def check_split(dev, final):
    """개발에 사용한 사례나 상품, 띄어쓰기만 다른 질문이 최종 평가에 섞이면 중단한다."""
    dev_keys = set(_split_keys(dev))
    for key in _split_keys(final):
        if key in dev_keys:
            raise ValueError('split leakage')


def write(path, value):
    path.parent.mkdir(exist_ok=True, parents=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
