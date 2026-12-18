"""Isolated Elasticsearch replay of locked development interpretations."""
import json
from time import perf_counter
from urllib.request import Request, urlopen
from urllib.error import HTTPError
from uuid import uuid4

from .phase2 import CATALOG, SET, RUNS, read, write, digest, catalog_lock
from .phase3 import groups
from .phase4 import HOME, encoder, vectors, fuse, check_version

OUT=RUNS/'phase4-es'
URL='http://127.0.0.1:19200'
MODES=('base','lex','vec','both')


def filters(row,aliases):
    x=row['input']
    excluded=groups(x['excludedIngredients'],aliases)
    terms=groups(row['cart'],aliases)-excluded
    if not terms:
        return {'match_none':{}}
    return {'bool':dict(minimum_should_match=1,
        should=[dict(constant_score=dict(filter=dict(term=dict(keys=k)))) for k in sorted(terms)],
        filter=[dict(term=dict(keys=k)) for k in sorted(groups(x['requiredIngredients'],aliases))],
        must_not=[dict(term={field:k}) for field in ['keys','stepKeys'] for k in sorted(excluded)])}


def base_query(row,aliases):
    return dict(query=filters(row,aliases),sort=[{'_score':'desc'},{'rid':'asc'}])


def combine(base,lex,vec):
    for ids in [base,lex,vec]:
        if len(ids)!=len(set(ids)) or not set(ids)<=set(base):
            raise ValueError('duplicate or filter leakage')
    return dict(base=base,lex=fuse(base,lex),vec=fuse(base,vec),both=fuse(base,lex,vec))


def verify(row,base,fetch):
    text=row['input']['semanticQuery'].strip()
    if not text or not base:
        return base,[],[]
    return base,*fetch(text)


def api(path,body=None,method='GET'):
    bulk=isinstance(body,bytes)
    data=body if bulk or body is None else json.dumps(body).encode()
    req=Request(URL+path,method=method,data=data,headers={'Content-Type':
        'application/x-ndjson' if bulk else 'application/json'})
    try:
        with urlopen(req,timeout=60) as res:
            return json.load(res)
    except HTTPError as err:
        raise ValueError(err.read()[:500]) from err


def index_data(data,aliases,encode):
    import numpy as np
    docs={k:'\n'.join([r['title'],r['ingredientsText'],*r['steps']])
          for k,r in sorted(data['recipe'].items())}
    _,meta=vectors(docs,encode,'full')
    matrix=np.load(HOME/'full.npy',allow_pickle=False)
    index='/baro-eval-phase4-'+uuid4().hex
    props={k:dict(type='keyword') for k in ['keys','stepKeys','rid']}
    props.update(text=dict(type='text',analyzer='nori',similarity='BM25'),
                 vector=dict(type='dense_vector',dims=384,index=True,similarity='cosine',
                             index_options=dict(type='hnsw')))
    api(index,dict(settings=dict(number_of_shards=1,number_of_replicas=0),
                   mappings=dict(dynamic='strict',properties=props)),'PUT')
    lines=[]
    for i,(rid,text) in enumerate(docs.items()):
        doc=data['recipe'][rid]
        lines.extend([dict(create=dict(_id=rid)),dict(rid=rid,text=text,
            keys=sorted(groups(doc['ingredientKeys'],aliases)),
            stepKeys=sorted(groups(doc['stepIngredientKeys'],aliases)),vector=matrix[i].tolist())])
    result=api(index+'/_bulk?refresh=true',''.join(json.dumps(x)+'\n' for x in lines).encode(),'POST')
    if result['errors'] or api(index+'/_count')['count']!=len(docs):
        raise ValueError('incomplete snapshot')
    return index,meta


def run():
    data,prev=read(CATALOG),read(RUNS/'phase3.json')
    check_version(catalog_lock(data),read(SET/'lock.json')['catalog'])
    check_version(prev['catalog'],catalog_lock(data))
    check_version(digest(prev),read(RUNS/'phase4-full.json')['source'])
    aliases={t:g[0] for g in data['names'] for t in g}
    encode=encoder()
    index,meta=index_data(data,aliases,encode)
    print(index,flush=True)
    def hits(query):
        res=api(index+'/_search',dict(query,size=726,_source=False),'POST')
        if res['timed_out'] or res['_shards']['failed']:
            raise ValueError('incomplete query')
        return [x['_id'] for x in res['hits']['hits']]
    def execute(row,mode):
        start=perf_counter()
        base=hits(base_query(row,aliases))
        def fetch(text):
            lex,vec=[],[]
            condition=filters(row,aliases)
            if mode in ('lex','both'):
                lex=hits(dict(query=dict(bool=dict(filter=[condition],must=[dict(match=dict(text=text))])),
                              sort=[{'_score':'desc'},{'rid':'asc'}]))
            if mode in ('vec','both'):
                v,_=encode(['query: '+text])
                vec=hits(dict(knn=dict(field='vector',query_vector=v[0].tolist(),filter=condition,
                                       k=len(base),num_candidates=726)))
                check_version(sorted(vec),sorted(base))
            return lex,vec
        b,l,v=verify(row,base,fetch)
        ids=fuse(b,l,v)
        ms=(perf_counter()-start)*1000
        check_version(base,[x['id'] for x in row['pool']])
        check_version(ids,combine(b,l,v)[mode])
        return ids,ms
    for mode in MODES:
        execute(prev['rows'][0],mode)
    rows=[]
    for i,r in enumerate(prev['rows']):
        times,ranks={},{}
        for j in range(4):
            m=MODES[(i+j)%4]
            ranks[m],times[m]=execute(r,m)
        rows.append(dict(case=r['case'],repeat=r['repeat'],ranks=ranks,times=times))
    write(OUT/'run.json',dict(index=index,version=api('/')['version']['number'],
          source=digest(prev),vectors=meta['checksum'],rows=rows))


if __name__=='__main__':
    run()
