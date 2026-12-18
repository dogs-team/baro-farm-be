"""Publish per-request decisions without keys, prompts, or live dependencies."""
from html import escape
from .phase6 import ARMS, DATA, OUT, read, write


def publish(report, data, mapping, grades):
    rows=report['rows']
    keys={(c,k):token for token,(c,k,_) in mapping.items()}
    compact=[]
    for r in rows:
        rid=r.get('choice',{}).get('recipeId')
        compact.append({k:v for k,v in r.items() if k not in (
            'products','calls','answers','choice','cards','checkMs','query','server','personalized')} |
            dict(ms=round(r['time'],2),usd=round(sum(c['usd'] or 0 for c in r['calls']),7),
                 selections=[keys[r['case'],k] for k in r['ids']],selected=rid,
                 answer=r.get('choice',{}).get('answer',''),steps=r.get('choice',{}).get('stepNumbers',[])))
    result={k:v for k,v in report.items() if k!='rows'}
    result['files']=read(OUT/'freeze.json')['hashes']
    result['grades']={k:[c,rid,grades[c,rid]] for k,(c,rid,_) in mapping.items()}
    result['rows']=[{k:v for k,v in r.items() if k not in ('time','ids')} for r in compact]
    path=DATA/'result.json'
    if path.exists() and read(path)!=result:
        raise ValueError('archived result changed')
    write(path,result)
    index={(r['case'],r['repeat'],r['arm']):r for r in rows}
    def panel(r):
        a=r.get('choice',{})
        doc=data['recipe'].get(a.get('recipeId'),{})
        title=escape(r['title'] or ('보류' if r['status']=='NO_MATCH' else '검증 거절'))
        pool=' · '.join(escape(data['recipe'][k]['title']) for k in r['ids']) or '없음'
        steps=''.join(f'<li value="{i}">{escape(doc["steps"][i-1])}</li>' for i in a.get('stepNumbers',[]))
        badges=''.join(f'<span class="v{int(r[key])}">{label} {"✓" if r[key] else "×"}</span>'
                       for key,label in [('exact','조건 일치'),('hit','3위 내 적중'),('ok','선택 적합'),
                                         ('grounded','전체 근거'),('sufficient','인용 충분')] if key in r)
        alert='<b>여러 카드에 같은 상품 표시</b>' if r['repeatedProduct'] else ''
        return f"""<section><small>{'초기 기준선' if r['arm']=='old' else '맞춤형 RAG'}</small>
        <h3>{title}</h3>{badges}<p>{escape(a.get('answer') or r['status'])}</p>{alert}
        <small>검색 후보</small>{pool}<ol>{steps}</ol></section>"""
    body=[]
    for case,rep in sorted({k[:2] for k in index}):
        x,y=[index[case,rep,a] for a in ARMS]
        kind='개선' if y['joint']>x['joint'] else '악화' if y['joint']<x['joint'] else '동률'
        body.append(f"""<details data-kind="{kind}"><summary><i>{case} · {rep}회</i>
          {escape(x['query'])} <strong>{kind}</strong></summary><div>{panel(x)}{panel(y)}</div></details>""")
    (OUT/'index.html').write_text("""<!doctype html><html lang="ko"><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>레시피 추천 최종 비교</title>
<style>body{max-width:1020px;margin:5vh auto;padding:0 4%;background:#f6f6ef;color:#16372f;font:16px/1.65 system-ui;word-break:keep-all}
h1,h3{margin:.2em 0}details,button{background:white;border:1px solid #d7e3dc;border-radius:12px;margin:8px 0}
summary,button{cursor:pointer;padding:14px;font-weight:600}button{padding:8px 18px;font:inherit}
button.on{background:#175948;color:white}i,small{font:14px/2 system-ui;color:#487263;margin-right:12px}
small{display:block;margin-top:10px}strong{float:right}div{display:grid;grid-template-columns:1fr 1fr}
section{padding:0 20px 12px}span{display:inline-block;background:#e5f4ea;padding:2px 6px;margin:3px;font-size:13px;border-radius:6px}
.v0,b{background:#fce9e2;color:#973c29}ol{padding-left:20px;font-size:14px} @media(max-width:700px){div{display:block}strong{float:none}}
</style><small>바로팜 · PHASE 6</small><h1>장바구니 추천 30문장 비교</h1>
<p>한 문장마다 두 번 실행했어요. 적합한 요리를 고르고 표시한 단계로 답변을 뒷받침했을 때 성공으로 봐요.
행을 열면 검색 순서와 실제 답변, 인용한 단계를 비교할 수 있어요. 동률에는 두 방식이 모두 실패한 경우도 포함돼요.</p>
<nav></nav>""" + ''.join(body) + """<script>
const rows=[...document.querySelectorAll('details')];
for(const kind of ['전체','개선','동률','악화']){
 const button=document.createElement('button'),keep=r=>kind==='전체'||r.dataset.kind===kind;
 button.textContent=kind+' '+rows.filter(keep).length;
 button.onclick=()=>{document.querySelectorAll('button').forEach(b=>b.classList.toggle('on',b===button));
 rows.forEach(r=>r.hidden=!keep(r))};
 document.querySelector('nav').append(button);if(kind==='전체')button.click()
}</script></html>""",encoding='utf-8')
