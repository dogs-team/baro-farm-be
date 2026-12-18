"""Local browser smoke test with archived development API responses and simulated cart writes."""
import json
import subprocess
from tempfile import TemporaryDirectory
from pathlib import Path
from .phase2 import ROOT, RUNS, load, read

START = """
const log=[], items=fixture.cart, samples=fixture.samples;
window.fetch=async(path,options)=>{
  const body=JSON.parse(options.body);
  log.push([path,body]);
  if(path==='/add')items.push({productName:'담은 상품',quantity:1});
  const reply=path==='/recommend'?samples[body.query]:
    path==='/options'?[{unit:'팩',inventoryId:'demo',quantity:2}]:items;
  return {ok:true,json:async()=>reply};
};
"""
CHECK = """
window.onload=async()=>{
 const el=s=>document.querySelector(s), check=v=>{if(!v)throw Error('unexpected screen')};
 try{
  for(const [query,sample] of Object.entries(samples)){
   check(!el('#query').value && el('#submit').disabled);
   el('#query').value=query;
   el('#query').oninput();
   await el('#submit').onclick();
   const text=el('main').textContent;
   check(text.includes(sample.recipeName||'추천을 보류했어요'));
   if(sample.source)check(text.includes(sample.source.recipeId)&&text.includes(sample.instructions));
   if(sample.source)check(sample.evidenceSteps.every(s=>text.includes(s.number+'단계 '+s.text)));
   if(query.includes('양파'))check(text.includes('양파 제외'));
   if(query.includes('따끈한'))check(text.includes('사용한 장바구니 재료양파'));
   if(query.includes('양파')){
     const count=items.length;
     await el('.buy button').onclick();
     await el('.buy button').onclick();
     check(el('main').textContent.includes('담은 상품')&&items.length===count+1);
     await el('#submit').onclick();
   }
   el('#reset').click();
   check(!el('#query').value);
  }
  check(log.filter(([p,b])=>p==='/recommend').every(([p,b])=>Object.keys(b).join()==='query'));
  document.title='PASS';
 }catch(e){document.title='FAIL '+e.stack}
};
"""

def run(chrome):
    rows=read(RUNS/'v3base01/rows.json')
    samples={r['request']['query']:r['response'] for r in rows
             if r['caseId'] in ('D01','D04','D07') and r['repeat']==1}
    assert len(samples)==3
    fixture=json.dumps(dict(cart=load('dev')[0]['cart'],samples=samples)).replace('</','<\\/')
    html=(ROOT/'docs/reports/recipe-response-viewer.html').read_text().replace(
        '<script>', '<script>const fixture='+fixture+';'+START+CHECK,1)
    with TemporaryDirectory() as work:
        file=Path(work)/'check.html'
        file.write_text(html)
        result=subprocess.check_output([chrome,'--headless','--disable-background-networking',
                    '--no-first-run','--user-data-dir='+work+'/profile','--dump-dom',file.as_uri()],
                    text=True,timeout=35)
        if '<title>PASS</title>' not in result:
            raise ValueError(result.partition('<title>')[2][:360])
        print('PASS D01 D04 D07, reset and simulated add')


if __name__=='__main__':
    import sys
    run(sys.argv[1])
