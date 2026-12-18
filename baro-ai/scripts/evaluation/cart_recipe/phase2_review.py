"""Make a local, optional calibration sheet without scores or ranks."""
from html import escape
import json
from .phase2_score import RUNS, score, read, load, CATALOG


def render(folder):
    report = score(folder)
    recipes = read(CATALOG)['recipe']
    cases = {c['caseId']: c for c in load('dev')}
    responses = {r['caseId']: r['response'] for r in read(folder/'rows.json')
                 if r['repeat'] == 1 and r.get('response')}
    cards = []
    for x in report['details']:
        if x['repeat'] != 1 or x['result'] != 'PARTIAL':
            continue
        cid = x['caseId']
        c = cases[cid]
        rid = responses[cid]['source']['recipeId']
        r = recipes[rid]
        products = ' · '.join(p['productName'] for p in c['cart'])
        steps = ''.join('<li>' + escape(s) + '</li>' for s in r['steps'])
        choices = ''.join(f'<label><input type="radio" name="{escape(cid)}" value="{v}">{name}</label>'
                          for v, name in [('2','적합'), ('1','부분 적합'), ('0','부적합'), ('skip','모르겠어요')])
        cards.append(f"""<section data-source="{escape(rid)}" data-case="{escape(cid)}">
<small>{escape(cid)}　장바구니 · {escape(products)}</small>
<h2>{escape(c['body']['query'])}</h2><h3>{escape(r['title'])}</h3>
<p>{escape(r['ingredientsText'])}</p><details><summary>조리 과정 보기</summary><ol>{steps}</ol></details>
<fieldset><legend>이 요청에 맞는 요리인가요?</legend>{choices}</fieldset>
<textarea aria-label="판단 이유" placeholder="이유는 선택 사항이에요"></textarea></section>""")
    header = """<!doctype html><html lang="ko"><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>장바구니 레시피 검토</title><style>
body{margin:auto;max-width:720px;padding:24px;background:#f4f6ef;color:#172f27;font:16px/1.65 system-ui}
section,footer{background:white;border:1px solid #d6e1d6;padding:22px;border-radius:18px;margin:20px 0}
small,summary{color:#27624a}h2{font-size:21px}p,li{white-space:pre-line}fieldset{border:0;padding:14px 0}
label,summary,button{cursor:pointer}label{display:inline-block;padding:8px}textarea{width:98%;font:inherit}
footer{position:sticky;bottom:8px;display:flex;align-items:center;justify-content:space-between}
button{background:#16583f;color:white;border:0;border-radius:10px;padding:12px;font:inherit}
</style><h1>이 요리, 요청에 맞을까요?</h1>
장바구니 재료는 하나 이상 쓰면 돼요. 꼭 넣거나 빼 달라는 조건을 어기면 부적합이에요.
선호를 일부만 만족하면 부분 적합을 골라 주세요. 원하는 만큼만 답하고 닫기 전에 저장해 주세요."""
    script = """<footer><output></output><button>검토 파일 저장</button></footer>
<script>
const cards = [...document.querySelectorAll('section')];
function answers(){
 return cards.filter(c=>c.querySelector(':checked')).map(c=>({
 caseId:c.dataset.case,recipeId:c.dataset.source,choice:c.querySelector(':checked').value,
 note:c.querySelector('textarea').value}));
}
function update(){document.querySelector('output').textContent=answers().length+' / '+cards.length+'건 검토';}
document.onchange=update;
update();
document.querySelector('button').onclick=()=>{
 const a=document.createElement('a');
 const data={capture:CAPTURE,answers:answers()};
 a.href=URL.createObjectURL(new Blob([JSON.stringify(data,null,2)],{type:'application/json'}));
 a.download='v3-review.json';
 a.click();setTimeout(()=>URL.revokeObjectURL(a.href),1000);
};
</script></html>"""
    return header + ''.join(cards) + script.replace('CAPTURE', json.dumps(report['rows']))


if __name__ == '__main__':
    import sys
    if len(sys.argv) != 2 or not sys.argv[1].isalnum():
        raise SystemExit('provide a capture name')
    folder = RUNS / sys.argv[1]
    (folder / 'review.html').write_text(render(folder), encoding='utf-8')
