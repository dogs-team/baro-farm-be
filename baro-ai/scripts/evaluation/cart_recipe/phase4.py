"""Local rank fusion. Development candidates only; no paid calls or index writes."""
from collections import Counter, defaultdict
from hashlib import sha256
from math import log, log2
from statistics import mean
from time import perf_counter

from .phase2 import CATALOG, RUNS, SET, ROOT, catalog_lock, digest, load, read, write
from .phase3 import candidates, rank

HOME = ROOT/'build/phase4'
MODES = ('base','lex','vec','both')


def check_version(actual, expected):
    if actual != expected:
        raise ValueError('model, source or dimension mismatch')


def bm25(docs):
    postings = defaultdict(list)
    avg = mean(map(len, docs.values()))
    for key, terms in docs.items():
        for token, freq in Counter(terms).items():
            weight = freq * 2.2 / (freq + 1.2 * (0.25 + 0.75 * len(terms)/avg))
            postings[token].append((key, weight))

    def lookup(tokens):
        scores = Counter()
        for token in sorted(set(tokens)):
            items = postings.get(token, [])
            idf = log((len(docs)+1)/(len(items)+0.5))
            for key, w in items:
                scores[key] += idf*w
        return sorted(scores, key=lambda k: (-scores[k], k))
    return lookup


def fuse(base, *others):
    scores = {k: 1/(60+n) for n,k in enumerate(base, 1)}
    for other in others:
        for n,k in enumerate((i for i in other if i in scores), 1):
            scores[k] += 1/(60+n)
    return sorted(base, key=lambda k: -scores[k])


def search(base, query, lexical, vector, trace=None):
    if not query.strip() or not base or not (lexical or vector):
        return base, None
    allowed = set(base)
    extras = []
    error = None
    for name, fn in [('lex',lexical), ('vec',vector)]:
        if fn:
            try:
                ids = [k for k in fn(query) if k in allowed]
            except (RuntimeError, OSError, ValueError) as exc:
                error = type(exc).__name__
                continue
            if trace is not None:
                trace[name] = ids
            extras.append(ids)
    return fuse(base, *extras), error


def quality(ids, grades):
    if any(k not in grades for k in ids[:3]):
        raise ValueError('ungraded candidate')
    scores = [grades[k] for k in ids[:3]]
    hits = scores.count(2)
    def dcg(values):
        return sum((2**v-1)/log2(j+2) for j,v in enumerate(values[:3]))
    return dict(hit1=int(scores[:1]==[2]), hit3=int(hits>0), precision=hits/3,
                recall=hits/list(grades.values()).count(2),
                ndcg=dcg(scores)/dcg(sorted(grades.values(), reverse=True)))


def encoder():
    import numpy as np
    import onnxruntime as ort
    from tokenizers import Tokenizer
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 4
    session = ort.InferenceSession(str(HOME/'model.onnx'), opts, providers=['CPUExecutionProvider'])
    tokenizer = Tokenizer.from_file(str(HOME/'tokenizer.json'))
    tokenizer.enable_truncation(max_length=512)
    tokenizer.enable_padding(pad_id=tokenizer.token_to_id('<pad>'), pad_token='<pad>')
    def encode(texts):
        batch = tokenizer.encode_batch(texts)
        mask = np.array([x.attention_mask for x in batch], dtype=np.int64)
        inputs = {'input_ids': np.array([x.ids for x in batch], dtype=np.int64),
                  'attention_mask': mask, 'token_type_ids': np.zeros_like(mask)}
        states = session.run(None, {k.name:inputs[k.name] for k in session.get_inputs()})[0]
        pooled = (states*mask[:,:,None].astype('float32')).sum(axis=1)
        v = pooled / np.linalg.norm(pooled,axis=1,keepdims=True)
        if v.shape != (len(batch),384) or not np.isfinite(v).all():
            raise ValueError('invalid embedding')
        return v, sum(bool(x.overflowing) for x in batch)
    return encode


def vectors(docs, encode, variant):
    import numpy as np
    version = dict(model=read(HOME/'meta.json')['sha'], dimension=384, documents=digest(list(docs.items())),
                   hashes={f:sha256((HOME/f).read_bytes()).hexdigest() for f in ('model.onnx','tokenizer.json')})
    path = HOME/(variant+'.npy')
    if not path.exists():
        started = perf_counter()
        texts = ['passage: '+s for s in docs.values()]
        batches, truncated = [], 0
        for start in range(0,len(texts),8):
            v,n = encode(texts[start:start+8])
            batches.append(v)
            truncated += n
        np.save(path, np.concatenate(batches))
        write(path.with_suffix('.json'),dict(version=version, truncated=truncated,
              seconds=perf_counter()-started, checksum=sha256(path.read_bytes()).hexdigest()))
    meta = read(path.with_suffix('.json'))
    check_version(meta['version'],version)
    check_version(meta['checksum'],sha256(path.read_bytes()).hexdigest())
    matrix = np.load(path, allow_pickle=False)
    check_version(matrix.shape,(len(docs),384))
    def lookup(query):
        v,_ = encode(['query: '+query])
        scores = matrix @ v[0]
        return [k for _,k in sorted(zip(-scores,docs))]
    return lookup, meta


def run(variant='full'):
    from kiwipiepy import Kiwi
    data, prev = read(CATALOG), read(RUNS/'phase3.json')
    check_version(catalog_lock(data),read(SET/'lock.json')['catalog'])
    check_version(prev['catalog'],catalog_lock(data))
    queries = {c['caseId']:c['body']['query'] for c in load('dev')}
    check_version(Counter((r['case'],r['repeat']) for r in prev['rows']),
                  Counter((i,n) for i in queries for n in (1,2)))
    recipes = data['recipe']
    docs = {k: r['title'] if variant=='title' else '\n'.join([r['title'],r['ingredientsText'],*r['steps']])
            for k,r in sorted(recipes.items())}
    vec, meta = vectors(docs, encoder(), variant)
    kiwi = Kiwi(num_workers=1)
    def tokens(s):
        return [t.form for t in kiwi.tokenize(s) if t.tag.startswith(('N','V','SL','XR'))]
    index = bm25({k:tokens(v) for k,v in docs.items()})
    def lex(q):
        return index(tokens(q))
    vec('요리')
    aliases = {t:g[0] for g in data['names'] for t in g}
    results = []
    for row in prev['rows']:
        base = [x['id'] for x in row['pool']]
        check_version(row['query'],queries[row['case']])
        check_version(base,[r['id'] for r in rank(candidates(recipes.values(),row['cart'],row['input'],aliases),'id')])
        query = row['input']['semanticQuery']
        out = dict(case=row['case'],repeat=row['repeat'],query=query,exact=row['exact'],
                   violations=row['violations'],times={},errors={},ranks={},lists={'base':base})
        for mode in MODES:
            start = perf_counter()
            ids,error = search(base,query,lex if mode in ('lex','both') else None,
                               vec if mode in ('vec','both') else None,out['lists'])
            out['times'][mode] = (perf_counter()-start)*1000
            if error:
                out['errors'][mode] = error
            check_version(sorted(ids),sorted(base))
            if not query.strip():
                check_version(ids,base)
            out['ranks'][mode] = ids
        results.append(out)
    write(RUNS/('phase4-'+variant+'.json'),dict(rows=results,embedding=meta,source=digest(prev)))
    print(variant,meta['seconds'],meta['truncated'],sum(bool(r['errors']) for r in results))


if __name__ == '__main__':
    for variant in ('full','title'):
        run(variant)
