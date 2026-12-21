"""The only provider in smoke runs. Predetermined decisions, no expected labels."""
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import re
import threading
from time import sleep

from .evidence import digest


def reply(prompt, fields):
    if "intent" in fields:
        last = json.loads(prompt.rsplit("\n발화 ",1)[1])[-1]
        # Intentionally limited smoke double. It sees only the prompt, never case IDs or labels.
        words = "닭가슴살 닭고기 다시마 양배추 새송이버섯 느타리버섯 표고버섯 파프리카 브로콜리 고등어 대파 쪽파 새우젓 모시조개 소고기 순두부 연두부 두부 계란 달걀 감자 양파 어묵 시금치 바지락 애호박 오징어 전복 미역 토마토 오이 부추 배추 굴 밤 갈치 봄동 콩나물 단호박 마늘 찰옥수수 김 우유 생강".split()
        required, exclude = [], []
        for m in re.finditer('|'.join(words), last):
            negative = re.match(r'(?:은|는|을|를)?\s*(?:없이|없는|빼|안 들어|쓰지|제외|말고)', last[m.end():])
            terms = exclude if negative else required
            if m[0] not in terms:
                terms.append(m[0])
        preference = re.search(r'따뜻한 국물 요리|국물|볶음밥|볶음|나물|찌개|조림|무침|국수|죽|전골|구이', last)
        return dict(intent="RECOMMEND", items=[], conditionEvidence=[],
                    semanticQuery=preference[0] if preference else "",
                    excludedIngredients=exclude, requiredIngredients=required, homeIngredients=[], excludedTools=[])
    if "recipeId" in fields:
        docs = json.JSONDecoder().raw_decode(prompt.rsplit("\n후보 ",1)[1])[0]
        selected = docs[0]
        return dict(status="MATCH", recipeId=selected[0], stepNumbers=[1],
                    answer=selected[1] + "을 추천해요. " + selected[3][0]["text"])
    raise ValueError("unexpected model input")


@contextmanager
def fixed_provider(events, fault=None):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
                chunks = []
                while size := int(self.rfile.readline(128).split(b";")[0], 16):
                    chunks.append(self.rfile.read(size))
                    self.rfile.read(2)
                self.rfile.readline(128)
                req = json.loads(b"".join(chunks))
            else:
                req = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            prompt = req["messages"][-1]["content"]
            schema = req["response_format"]["json_schema"]["schema"]
            result = reply(prompt, schema["properties"])
            events.append(dict(prompt=digest(prompt), text=prompt, response=digest(result), stage=next(iter(result))))
            stage = {"intent":"interpret","status":"choose"}[next(iter(result))]
            if stage == fault:
                sleep(3.4)
                return
            body = json.dumps(dict(id="fixed", model=req["model"], object="chat.completion", created=1,
                              choices=[dict(index=0, finish_reason="stop", message=dict(
                              role="assistant", content=json.dumps(result,ensure_ascii=False)))])).encode()
            self.send_response(200)
            self.send_header("Content-Type","application/json")
            self.send_header("Content-Length",str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    with ThreadingHTTPServer(("127.0.0.1",0),Handler) as server:
        thread = threading.Thread(target=server.serve_forever,daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            server.shutdown()
            thread.join()
