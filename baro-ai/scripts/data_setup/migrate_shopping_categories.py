"""Apply the fixed shopping shelves to a local catalog, then verify shopping against ES.

Run during local catalog maintenance. Repeating an interrupted migration resumes from MySQL.
Only the serving product index is updated. Embeddings, inventory and shopping prices stay intact.
"""
import alias_events
import argparse
import json
import subprocess
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import UUID

from shopping_taxonomy import PRODUCT_PROJECTION_MAPPING, assignments, category_rows, category_sql, load_shelves

BATCH = 300
TARGETS = {'local': ('baro-shopping-recipe-mysql', 'baro_shopping', 19200),
           'eval': ('baro-shopping-taxonomy-mysql', 'baro_shopping_taxonomy_eval', 19222)}


def mysql(target, query):
    container, schema, _ = target
    command = ['docker', 'exec', '-i', container, 'sh', '-c',
               'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql -u"$MYSQL_USER" '
               '--default-character-set=utf8mb4 -BN "$1"', 'sh', schema]
    return subprocess.run(command, input=query, text=True, check=True, stdout=subprocess.PIPE).stdout


def products(target):
    result = {}
    query = 'SELECT BIN_TO_UUID(id),HEX(product_name),BIN_TO_UUID(category_id) FROM product;'
    for line in mysql(target, query).splitlines():
        pid, title, category = line.split('\t')
        result[UUID(pid)] = bytes.fromhex(title).decode(), UUID(category)
    return result


def desired_rows(shelves, stored):
    manifest = {pid: (title, shelf) for pid, title, shelf in assignments(shelves)}
    known = {shelf.id: shelf for shelf in shelves.values()}
    rows = []
    for pid, (title, previous) in stored.items():
        if pid in manifest:
            expected, shelf = manifest[pid]
            if expected != title:
                raise ValueError(f'Product renamed since classification: {pid}')
        elif previous in known:
            shelf = known[previous]
        else:
            raise ValueError(f'Unclassified local product: {pid}')
        rows.append((pid, title, previous, shelf))
    return rows


def update_database(target, shelves, rows):
    tuples = [f"(X'{pid.hex}',X'{name.encode().hex()}',X'{old.hex}',X'{shelf.id.hex}')"
              for pid, name, old, shelf in rows]
    keep = ','.join(f"X'{row[0].hex}'" for row in category_rows(shelves))
    # Remove obsolete seed categories bottom up after moving all referenced products.
    cleanup = ('DELETE c FROM categories c LEFT JOIN categories kid ON kid.parent_id=c.id '
               'LEFT JOIN product p ON p.category_id=c.id WHERE kid.id IS NULL AND p.id IS NULL '
               f'AND c.id NOT IN ({keep});')
    sql = ('CREATE TEMPORARY TABLE changes(id binary(16) PRIMARY KEY,title varbinary(256),'
           'old_id binary(16),new_id binary(16)); CREATE TEMPORARY TABLE verified(ok int CHECK(ok=1));'
           + ''.join('INSERT INTO changes VALUES ' + ','.join(tuples[n:n+BATCH]) + ';'
                     for n in range(0, len(tuples), BATCH))
           + 'SET TRANSACTION ISOLATION LEVEL SERIALIZABLE; START TRANSACTION;'
           + category_sql(shelves)
           + f'INSERT INTO verified SELECT COUNT(*)={len(rows)} FROM product;'
           + 'INSERT INTO verified SELECT NOT EXISTS(SELECT 1 FROM changes c LEFT JOIN product p '
           'ON p.id=c.id WHERE p.id IS NULL OR BINARY p.product_name<>c.title OR p.category_id<>c.old_id);'
           'UPDATE product p JOIN changes c ON c.id=p.id SET p.category_id=c.new_id WHERE p.category_id<>c.new_id;'
           + cleanup * 3
           + f'INSERT INTO verified SELECT COUNT(*)={len(list(category_rows(shelves)))} FROM categories; COMMIT;')
    mysql(target, sql)


def retire_derived_columns(target):
    # MySQL owns the browsing category. The old recipe key was derived from a category.
    columns = {row.split('\t', 1)[0] for row in mysql(target, 'SHOW COLUMNS FROM categories;').splitlines()}
    obsolete = [name for name in ('recipe_ingredient_name', 'category_resolved') if name in columns]
    if obsolete:
        mysql(target, 'ALTER TABLE categories ' + ','.join('DROP COLUMN ' + name for name in obsolete) + ';')


class LocalIndex:
    def __init__(self, port):
        self.base = f'http://127.0.0.1:{port}'

    def call(self, method, path, data=None, ndjson=False):
        body = None if data is None else (data if ndjson else json.dumps(data)).encode()
        req = Request(self.base + path, data=body, method=method,
                      headers={'Content-Type': 'application/x-ndjson' if ndjson else 'application/json'})
        try:
            with urlopen(req, timeout=240) as response:
                return json.load(response)
        except HTTPError as e:
            raise RuntimeError(f'{method} {path}: {e.code} {e.read(1000).decode()}') from e

    def reconcile(self, rows, write):
        mapping = self.call('GET', '/product/_mapping')
        index, = mapping
        if write:
            meta = dict(mapping[index]['mappings'].get('_meta', {}))
            for obsolete in ('shoppingCategorySource', 'shoppingCategoryRevision', 'shoppingSourceSequence'):
                meta.pop(obsolete, None)
            meta['shoppingCatalogLayout'] = 'fixed-shelves'
            self.call('PUT', f'/{index}/_mapping', {
                '_meta': meta, 'properties': PRODUCT_PROJECTION_MAPPING})
        count = self.call('GET', f'/{index}/_count')['count']
        if count != len(rows):
            raise ValueError(f'Catalog membership differs: {count} ES documents, {len(rows)} DB rows')
        if not rows:
            return index, 0
        fields = 'productName,recipeIngredientName,' + ','.join(rows[0][3].projection())
        changed = 0
        for start in range(0, len(rows), BATCH):
            batch = rows[start:start + BATCH]
            hits = self.call('POST', f'/{index}/_mget?_source_includes={fields}',
                             {'ids': [str(r[0]) for r in batch]})
            lines = []
            for (pid, title, _, shelf), hit in zip(batch, hits['docs'], strict=True):
                actual = hit.get('_source', {})
                if actual.get('productName') != title:
                    raise ValueError(f'Product identity differs in ES: {pid}')
                doc = shelf.projection()
                if any(actual.get(k) != v for k, v in doc.items()) or 'recipeIngredientName' in actual:
                    changed += 1
                    if write:
                        lines.extend((json.dumps({'update': {'_id': str(pid), 'if_seq_no': hit['_seq_no'],
                                                            'if_primary_term': hit['_primary_term']}}),
                                      json.dumps({'script': {'source': """
                                          ctx._source.putAll(params.doc);
                                          ctx._source.remove('recipeIngredientName');
                                          ctx._source.remove('ingredientNormalization');
                                          ctx._source.remove('normalizedIngredientName');
                                      """, 'params': {'doc': doc}}})))
            if lines:
                response = self.call('POST', f'/{index}/_bulk', '\n'.join(lines)+'\n', ndjson=True)
                alias_events.record_bulk(response, self.base)
                if response['errors']:
                    raise RuntimeError(next(i for i in response['items'] if 'error' in i['update']))
            if write and start and start % (BATCH * 15) == 0:
                print(f"{index}: checked {start + len(batch)} products", flush=True)
        if write:
            self.call('POST', f'/{index}/_refresh')
        return index, changed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['plan', 'apply', 'verify'])
    parser.add_argument('--target', choices=TARGETS, required=True)
    args = parser.parse_args()
    target = TARGETS[args.target]
    shelves = load_shelves()
    rows = desired_rows(shelves, products(target))
    es = LocalIndex(target[2])
    vectors = {'query': {'exists': {'field': 'vector'}}}
    before = es.call('POST', '/product/_count', vectors)['count']
    if args.action == 'apply':
        update_database(target, shelves, rows)
        index, updated = es.reconcile(rows, True)
        print(json.dumps(dict(index=index, updated=updated)), flush=True)
        rows = desired_rows(shelves, products(target))
    db_changes = sum(old != s.id for _, _, old, s in rows)
    index, es_changes = es.reconcile(rows, False)
    after = es.call('POST', '/product/_count', vectors)['count']
    print(json.dumps(dict(index=index, products=len(rows), dbChanges=db_changes, esChanges=es_changes,
                          vectors=after, shelves=len(shelves))), flush=True)
    if args.action != 'plan' and (db_changes or es_changes or before != after):
        raise RuntimeError('Local category migration verification failed')
    if args.action == 'apply':
        retire_derived_columns(target)


if __name__ == '__main__':
    main()
