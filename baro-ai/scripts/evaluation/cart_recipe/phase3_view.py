"""Local comparison of development candidates. No remote content or model calls."""
from html import escape


def render(rows, recipes, path):
    def names(values):
        return escape(' · '.join(values) or '없음')

    def card(position, item):
        rid = item['id']
        return f"""<details><summary><b>{position}위　{escape(item['title'])}</b>
        <p>장바구니 {item['score']}점　{names(item['used'])}</p>
        보유 {item['owned']}/{item['total']}종 ({item['owned']/item['total']:.1%})　
        <strong>부족 {len(item['missing'])}종</strong></summary>
        <p>보유 목록에 없는 재료<br>{names(item['missing'])}</p>
        <p>재료표 원문<br>{escape(recipes[rid]['ingredientsText'])}</p><small>{escape(rid)}</small></details>"""

    def column(row, policy, heading):
        body = ''.join(card(i, x) for i,x in enumerate(row['top'][policy], 1))
        return f"<div><h3>{heading}</h3>{body or '검색 후보 없음'}</div>"

    pages, options = [], []
    for r in sorted(rows, key=lambda x: (x['case'], x['repeat'])):
        key = f"{r['case']}-{r['repeat']}"
        selected = 'selected' if key == 'D11-1' else ''
        options.append(f'<option value="{key}" {selected}>{key}　{escape(r["query"])}</option>')
        intent = r['input']
        notice = '' if r['exact'] else '<p class="warn">모델이 추출한 필수·제외 목록이 개발용 기대값과 달라요.</p>'
        pages.append(f"""<section id="{key}" {'' if selected else 'hidden'}>
        <h2>{escape(r['query'])}</h2>{notice}
        <p>장바구니　{names(r['cart'])}<br>모델이 해석한 필수　{names(intent['requiredIngredients'])}
        <br>제외　{names(intent['excludedIngredients'])}　/　집에 보유　{names(intent['homeIngredients'])}</p>
        <b>후보 {r['count']}편</b>　장바구니 재료를 전부 요구하면 {r['andCount']}편
        <article>{column(r,'id','현재 · 동점이면 ID 순')}
        {column(r,'missing','실험 · 동점이면 부족한 종류가 적은 순')}</article></section>""")
    path.write_text("""<!doctype html><html lang="ko"><meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1"><title>바로팜 · 순위 비교</title>
    <style>body{font:16px/1.6 system-ui;background:#f4f7f4;color:#162e26;margin:4vh auto;padding:0 5%;max-width:1000px}
    article{display:grid;grid-template-columns:1fr 1fr;gap:20px}details,select,button{background:white;
    border:1px solid #cedbd2;border-radius:13px;padding:16px;font:inherit;color:inherit;margin:5px 0}
    select{width:100%}button{padding:7px 14px}summary,button,select{cursor:pointer}small{overflow-wrap:anywhere}
    strong,h3,button{color:#006647}details p{margin:6px 0}.warn{color:#963910}
    @media(max-width:700px){article{display:block}}</style>
    <small>바로팜　/　PHASE 3</small><h1>동점일 때 어떤 요리가 먼저 나올까?</h1>
    <p>장바구니와 겹치는 재료 한 종류당 1점이에요. 카드를 누르면 부족한 재료와 원문이 보여요.</p>
    <nav>""" + ' '.join(f'<button onclick="show(\'{i}-1\')">{label}</button>' for i,label in
        [('D11','감자만'),('D12','양파 추가'),('D20','전복죽'),('D41','고등어조림'),('D58','밤 반찬')]) +
        '</nav><select aria-label="개발 요청과 반복 번호" onchange="show(this.value)">' + ''.join(options) +
        '</select>' + ''.join(pages) + """
        <hr>개발 60문장 × 2회 · 검색 단계만 비교했어요. 충족률 순과 부족 수 순은 이번 데이터에서 같아요.
        양념과 물도 세므로 실제 구매 수량과 다를 수 있어요.
        <script>function show(id){document.querySelector('select').value=id;
        document.querySelectorAll('section').forEach(s=>s.hidden=s.id!==id)}</script></html>""", encoding='utf-8')
