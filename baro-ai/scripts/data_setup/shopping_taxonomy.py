"""Fixed shopping aisles and the reviewed local product-to-aisle manifest."""
import csv
from dataclasses import dataclass
from functools import cache, cached_property
from pathlib import Path
from uuid import NAMESPACE_URL, UUID, uuid5

ROOT = Path(__file__).resolve().parents[3]
SHELVES = ROOT / 'baro-shopping/src/main/resources/catalog/shopping-shelves.csv'
PRODUCTS = ROOT / 'baro-ai/data/recommendations/product-shopping-categories.csv'

# Projection shared by product-index bootstrap and the local catalog migration.
PRODUCT_PROJECTION_MAPPING = {
    'productCategoryPathCodes': {'type': 'keyword'},
    'productShelfCode': {'type': 'keyword'},
    'categoryResolved': {'type': 'boolean'},
    'normalizedIngredientName': {'type': 'keyword'},
    'ingredientNormalization': {'type': 'object', 'enabled': False},
}


@cache
def category_id(*path):
    return uuid5(NAMESPACE_URL, 'barofarm:shopping:category/' + '/'.join(path))


def code(uid):
    return 'SHOP_' + uid.hex.upper()


@dataclass(frozen=True)
class Shelf:
    root: str
    name: str

    @cached_property
    def id(self):
        return category_id(self.root, self.name)

    def projection(self):
        return {'productCategoryId': str(self.id), 'productCategoryName': self.name,
                'productCategoryCode': code(self.id), 'productShelfCode': code(self.id),
                'productCategoryPathCodes': [code(category_id(self.root)), code(self.id)],
                'categoryResolved': True}


def load_shelves(path=SHELVES):
    result = {}
    with path.open(encoding='utf-8', newline='') as stream:
        for row in csv.DictReader(stream):
            key = row['root'], row['shelf']
            if not all(key) or key in result:
                raise ValueError(f'Invalid or duplicate shelf {key}')
            result[key] = Shelf(*key)
    return result


def assignments(shelves, products=PRODUCTS):
    seen = set()
    with products.open(encoding='utf-8-sig', newline='') as stream:
        for row in csv.DictReader(stream):
            if row['대분류'] == '판매 제외':
                continue
            pid = UUID(row['상품ID'])
            shelf = shelves.get((row['대분류'], row['중분류']))
            if not shelf or pid in seen:
                raise ValueError(f'Unknown shelf or duplicate product {pid}')
            seen.add(pid)
            yield pid, row['판매상품명'], shelf


def category_rows(shelves):
    roots = list(dict.fromkeys(s.root for s in shelves.values()))
    for order, root in enumerate(roots, 1):
        yield category_id(root), None, root, order
    for order, shelf in enumerate(shelves.values(), 1):
        yield shelf.id, category_id(shelf.root), shelf.name, order


def category_sql(shelves):
    values = []
    for uid, parent, name, order in category_rows(shelves):
        parent_sql = f"X'{parent.hex}'" if parent else 'NULL'
        values.append(f"(X'{uid.hex}','{name}','{code(uid)}',{parent_sql},{int(parent is not None)},"
                      f"{order},NOW(),NOW())")
    return ('INSERT INTO categories(id,name,code,parent_id,level,sort_order,created_at,updated_at) VALUES\n'
            + ',\n'.join(values) + '\nON DUPLICATE KEY UPDATE name=VALUES(name),code=VALUES(code),'
            'parent_id=VALUES(parent_id),level=VALUES(level),sort_order=VALUES(sort_order);')
