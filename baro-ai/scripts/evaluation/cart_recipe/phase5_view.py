"""Display saved responses locally. Timing cutoff is simulated."""
from html import escape
from .phase2 import read, CATALOG
from .phase5 import DIR

TITLES={'direct':'① 1위 직접 반환','explain':'② 1위 설명','choose':'③ 최대 3편 중 선택','short':'추가 실험 · 1위 설명 축약 입력'}
STATUS={'reject':'검증 보류','NO_MATCH':'적합한 요리 없음','no_candidate':'검색 전 보류 또는 후보 없음',
        'invalid_reference':'원문·단계 오류'}


def render():
    recipes=read(CATALOG)['recipe']
    rows=read(DIR/'validated.json')
    options, pages=[],[]
    for row in rows:
        key=f"{row['case']}-{row['repeat']}"
        q=escape(row['query'])
        selected=key=='D05-1'
        options.append(f'<option value="{key}" {"selected" if selected else ""}>{key}　{q}</option>')
        candidates='　'.join(f"{n}위 {escape(recipes[rid]['title'])}" for n,rid in enumerate(row['ids'],1))
        blocks=[]
        for arm,label in TITLES.items():
            x=row['arms'][arm]
            title=recipes[x['id']]['title'] if x['id'] else STATUS.get(x['status'],x['status'])
            if x['rejection']:
                why={'INGREDIENT_QUOTE':'재료 인용 오류','CART_ANCHOR':'상품 연결 오류',
                     'NO_MATCH_FIELDS':'추천 보류 응답 형식 오류','INGREDIENT_STATE':'보유 상태 오류'}
                title+=' · '+why.get(x['rejection'],x['rejection'])
                if x['picked'] in recipes:
                    title+=' (선택한 요리 '+recipes[x['picked']]['title']+')'
            grade={0:'부적합',1:'부분 적합',2:'적합',None:'판정 없음'}[x['grade']]
            timing='모델 호출 생략' if arm=='direct' or not row['ids'] else f"{x['ms']/1000:.2f}초"
            details=''
            if x['id']:
                doc=recipes[x['id']]
                quotes=''.join(f"<p>{n}단계　{escape(doc['steps'][n-1])}</p>" for n in x['steps'])
                cards=escape(' · '.join(x['cards']) or '없음')
                details=f"""<details><summary>인용 단계와 구매 카드 확인</summary>
                    {quotes}<p>카드가 있는 재료　{cards}</p></details>"""
            css='late' if x['late'] else ''
            blocks.append(f"""<article class="{css}"><small>{label}</small><h3>{escape(title)}</h3>
                <div class="shown"><b>{grade}</b>　{timing}　{'3초 초과' if x['late'] else ''}
                <p>{escape(x['answer'])}</p>{details}</div>
                <div class="blocked">3초 안에 응답하지 못해 추천을 보류해요.</div></article>""")
        pages.append(f"""<section id="{key}" {'' if selected else 'hidden'}><h2>{q}</h2>
            <p>고정한 검색 결과　{candidates or '없음'}</p><main>{''.join(blocks)}</main></section>""")
    html="""<!doctype html><html lang="ko"><meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1"><title>바로팜 · 최종 선택 실험</title>
    <style>body{background:#f0f5f2;color:#16372c;font:16px/1.65 system-ui;margin:3vh auto;padding:0 4%;max-width:1100px}
    select,button,article{background:white;border:1px solid #c6d8ce;border-radius:12px;padding:14px;font:inherit;color:inherit}
    select{display:block;width:100%;margin:14px 0}summary,button,select{cursor:pointer}button{padding:8px;margin:3px}
    main{display:grid;grid-template-columns:repeat(3,1fr);gap:12px}article:last-child{grid-column:1/-1}
    h3{margin:6px 0}b,summary{color:#007454}details p{white-space:pre-line;font-size:14px}
    .blocked,.limit .late .shown,.limit .late h3{display:none}.limit .late .blocked{display:block;color:#a34516}
    @media(max-width:730px){main{display:flex;flex-direction:column}}</style>
    <small>바로팜　/　PHASE 5</small><h1>같은 후보를 보고 어떤 요리를 추천했을까?</h1>
    <p>표시 시간은 최종 모델 호출만 측정했어요. 적합성은 요리에 매긴 개발용 예비 등급이에요.
    직접 반환은 원문 첫 단계를 연결하고, 모든 방식에서 전체 레시피는 원문을 유지해요.</p>"""
    html+=''.join(f'<button onclick="show(\'{i}\')">{escape(t)}</button>' for i,t in
                  [('D05-1','감자 국물'),('D06-1','감자 볶음'),('D20-1','전복죽'),('D49-1','버섯 장아찌'),('D13-1','조건 충돌')])
    html+='<select aria-label="평가 요청" onchange="show(this.value)">'+''.join(options)+'</select>'
    html+='<label><input type="checkbox" onchange="document.body.classList.toggle(\'limit\',this.checked)"> 3초 제한을 적용한 결과로 보기 (모의)</label>'
    html+=''.join(pages)+"""<script>function show(id){document.querySelector('select').value=id;
    document.querySelectorAll('section').forEach(s=>s.hidden=s.id!==id)}</script></html>"""
    (DIR/'compare.html').write_text(html,encoding='utf-8')


if __name__=='__main__':
    render()
