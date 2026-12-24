"""직접 색인한 상품의 변경 내역을 Elasticsearch에 기록하고 Java 앱에 사전 갱신과 원문 게시를 요청한다."""
import json
import os
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener, urlopen
from uuid import uuid4


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def admin_settings():
    base = os.environ.get("BARO_AI_ADMIN_URL", "http://127.0.0.1:18098").rstrip("/")
    target = urlsplit(base)
    if target.scheme not in ("http", "https") or target.hostname not in ("localhost", "127.0.0.1", "::1"):
        raise ValueError("BARO_AI_ADMIN_URL must point to the local recommendation app")
    token = os.environ.get("BARO_AI_ADMIN_TOKEN")
    if not token:
        raise RuntimeError("Configure BARO_AI_ADMIN_TOKEN for the local recommendation app")
    return base, token


def check_publication_settings():
    base, token = admin_settings()
    target = urlsplit(base)
    if (target.port == 0 or target.username is not None or target.query or target.fragment
            or not base.isascii() or any(c.isspace() for c in base)):
        raise ValueError("Invalid local admin endpoint")
    if not token.strip() or "\r" in token or "\n" in token or not all(ord(c) <= 255 for c in token):
        raise ValueError("Invalid admin header")


def admin(command, data=None):
    """Call the local recommendation app which owns publication and the dictionary."""
    base, token = admin_settings()
    request = Request(base + "/api/v1/search/admin/ingredients/" + command, method="POST",
                      data=json.dumps(data, ensure_ascii=False).encode() if data is not None else b"",
                      headers={"Content-Type": "application/json", "X-Admin-Token": token})
    with build_opener(NoRedirect()).open(request, timeout=240) as response:
        return json.load(response)["data"]


def record_bulk(response, base="http://127.0.0.1:19200"):
    ids = []
    for item in response["items"]:
        action, result = next(iter(item.items()))
        if 200 <= result["status"] < 300 or (action == "delete" and result["status"] == 404):
            ids.append(result["_id"])
    if not ids:
        return
    if not enabled(base):
        return
    queue = base + "/ingredient-alias-pending"
    job = Request(queue + "/_doc?refresh=true", data=json.dumps({"products": ids}).encode(),
                  headers={"Content-Type": "application/json"})
    with urlopen(job, timeout=30) as result:
        if json.load(result).get("result") != "created":
            raise RuntimeError("Product change could not be queued")
    with urlopen(Request(base + "/"), timeout=30) as response:
        cluster = json.load(response)["cluster_uuid"]
    admin("resume", {"cluster": cluster})


def enabled(base):
    queue = base + "/ingredient-alias-pending"
    try:
        with urlopen(Request(queue, method="HEAD"), timeout=30):
            pass
    except HTTPError as error:
        if error.code == 404:  # Bootstrap creates the queue before capturing the catalog.
            return False
        raise
    return True


def begin_deletions(ids, base="http://127.0.0.1:19200"):
    if not enabled(base):
        return {}
    tokens = {key: uuid4().hex for key in ids}
    payload = {"script": {"source": "ctx._source.ids.putAll(params.ids)", "params": {"ids": tokens}},
               "upsert": {"ids": tokens}}
    req = Request(base + "/ingredient-alias/_update/deleting?retry_on_conflict=8",
                  data=json.dumps(payload).encode(), headers={"Content-Type": "application/json"})
    with urlopen(req, timeout=30):
        pass

    return tokens


def finish_deletions(tokens, base="http://127.0.0.1:19200"):
    if tokens:
        script = ("for (def e : params.ids.entrySet()) { if (e.getValue().equals(ctx._source.ids[e.getKey()])) "
                  "{ ctx._source.ids.remove(e.getKey()); } }")
        payload = {"script": {"source": script, "params": {"ids": tokens}}}
        req = Request(base + "/ingredient-alias/_update/deleting?retry_on_conflict=8",
                      data=json.dumps(payload).encode(), headers={"Content-Type": "application/json"})
        with urlopen(req, timeout=30):
            pass
