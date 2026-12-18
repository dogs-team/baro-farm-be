"""Standalone development rank inspector, including all source ranks."""
from html import escape
from .phase2 import CATALOG, RUNS, load, read


def render():
    data = read(CATALOG)['recipe']
    queries = {r['caseId']:r['body']['query'] for r in load('dev')}
    modes = dict(base='기존 순위',lex='기존 + 어휘',vec='기존 + 벡터',both='기존 + 어휘 + 벡터')
    options, pages = [], []
    for r in sorted(read(RUNS/'phase4-full.json')['rows'],key=lambda r:(r['case'],r['repeat'])):
        cid = r['case']
        key = f"{cid}-{r['repeat']}"
        on = key=='D05-1'
        q = escape(queries[cid])
        options.append(f'<option value="{key}" {"selected" if on else ""}>{key}　{q}</option>')
        blocks = []
        for mode,label in modes.items():
            cards = []
            for i,k in enumerate(r['ranks'][mode][:3],1):
                ranks = {m: ids.index(k)+1 if k in ids else None for m,ids in r['lists'].items()}
                terms = [ranks['base']] + [ranks.get(m) for m in ('lex','vec') if m==mode or mode=='both']
                formula = ' + '.join(f'1/(60+{n})' if n else '0' for n in terms)
                detail = f'{formula} = {sum(1/(60+n) for n in terms if n):.6f}' if r['query'] and mode!='base' else '기존 순서 유지'
                line = '　'.join(f"{t} {ranks.get(m) or '—'}" for m,t in [('base','기존'),('lex','어휘'),('vec','벡터')])
                cards.append(f"""<details><summary>{i}위　{escape(data[k]['title'])}</summary>
                <p>{line}</p><code>{detail}</code><p>{escape(data[k]['ingredientsText'])}</p></details>""")
            blocks.append(f'<div><h3>{label}</h3>'+(''.join(cards) or '후보 없음')+'</div>')
        pages.append(f"""<section id="{key}" {'' if on else 'hidden'}><h2>{q}</h2>
        <p>검색용 선호　<b>{escape(r['query']) or '비어 있어 기존 순위 유지'}</b>　·　공통 후보 {len(r['lists']['base'])}편</p>
        <article>{''.join(blocks)}</article></section>""")
    html = """<!doctype html><html lang="ko"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <title>바로팜 · 검색 순위 비교</title><style>body{font:16px/1.65 system-ui;max-width:1050px;margin:4vh auto;padding:0 4%;background:#f2f6f4;color:#19362d}
    select,button,details{font:inherit;border-radius:10px;border:1px solid #c9dcd2;background:white;color:inherit;padding:12px;margin:4px 0}
    select{width:100%}button,select,summary{cursor:pointer}article{display:grid;grid-template-columns:1fr 1fr;gap:14px}b,h3{color:#006547}
    details p,code{font-size:14px;overflow-wrap:anywhere}summary{font-weight:600}@media(max-width:700px){article{display:block}}</style>
    <small>바로팜　/　PHASE 4</small><h1>같은 재료, 달라지는 순위</h1>
    <p>요리 이름을 누르면 원래 순위와 합산식, 재료표를 볼 수 있어요. 숫자는 각 목록의 순위이고 — 는 순위가 없다는 뜻이에요.</p>"""
    html += ' '.join(f'<button onclick="show(\'{c}-1\')">{label}</button>' for c,label in
                     [('D05','국물'),('D06','볶음'),('D20','전복죽'),('D41','고등어조림'),('D58','밤 반찬')])
    html += '<select aria-label="질문과 반복 번호" onchange="show(this.value)">'+''.join(options)+'</select>'
    html += ''.join(pages)+"""<script>function show(id){document.querySelector('select').value=id;
    document.querySelectorAll('section').forEach(s=>s.hidden=s.id!==id)}</script></html>"""
    (RUNS/'phase4.html').write_text(html, encoding='utf-8')


if __name__ == '__main__':
    render()
