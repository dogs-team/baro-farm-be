"""Launch the inspected Spring classes on loopback only. The stock app is untouched."""
from contextlib import contextmanager
from hashlib import sha256
import os
from pathlib import Path
from shutil import copyfile
import subprocess
from tempfile import TemporaryDirectory
from time import sleep
from zipfile import ZipFile

from .evidence import ROOT, write

PORT = 18198


def fingerprint(jar, source=None):
    source = source or Path(__file__).with_name("EvaluationApp.java")
    with ZipFile(jar) as z:
        hashes = {}
        for cls, symbol in (("RecipeRecommendService", b"RecipePurchaseService"),
                            ("RecipePurchaseService", b"PurchaseTarget"),
                            ("RecipeChoiceValidator", b"singleQuoteIn"),
                            ("RecipePrompts", b""), ("IngredientPrompts", b""), ("LlmClientConfig", b"gpt-6-luna")):
            name, = [f for f in z.namelist() if f.endswith("/" + cls + ".class")]
            content = z.read(name)
            if symbol not in content:
                raise ValueError("unexpected build " + cls)
            hashes[name] = sha256(content).hexdigest()
    return dict(jar=sha256(jar.read_bytes()).hexdigest(), classes=hashes,
                evaluator=sha256(source.read_bytes()).hexdigest())


def compile_app(jar, dest, build):
    with ZipFile(jar) as z:
        z.extractall(dest, [n for n in z.namelist() if n.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/"))])
    cp = f"{dest}/BOOT-INF/classes:{dest}/BOOT-INF/lib/*:{dest}"
    subprocess.run(["javac", "-proc:none", "-encoding", "UTF-8", "-classpath", cp, "-d", dest,
                    dest / "EvaluationApp.java"], check=True)
    for name, value in build["classes"].items():
        if sha256((dest/name).read_bytes()).hexdigest() != value:
            raise ValueError(name)
    return cp


@contextmanager
def application(folder, version, stub, trace=True, fault=None, approved_build=None):
    folder.mkdir(parents=True, exist_ok=False)
    jar, = (ROOT / "build/libs").glob("baro-ai-*.jar")
    env = {k:os.environ[k] for k in ("PATH","HOME","LANG","JAVA_HOME") if k in os.environ}
    env.update(SERVER_PORT=str(PORT), SERVER_ADDRESS="127.0.0.1", EVALUATION_DIR=str(folder.resolve()),
               EVALUATION_TRACE="on" if trace else "off", ELASTICSEARCH_URIS="http://127.0.0.1:19200",
               SHOPPING_SERVICE_URL="http://127.0.0.1:18083", SPRING_KAFKA_LISTENER_AUTO_STARTUP="false",
               SPRING_KAFKA_ADMIN_AUTO_CREATE="false", SPRING_DATA_ELASTICSEARCH_SKIP_REPOSITORY_INIT="true",
               BEST_REVIEW_BATCH_CRON="-", SPRING_CLOUD_CONFIG_ENABLED="false", EUREKA_CLIENT_ENABLED="false",
               BARO_RECIPE_INGREDIENTALIAS_ENABLED="true", CLOUD_AWS_S3_LOG_UPLOAD_ENABLED="false",
               OPENAI_API_KEY="fixed-only" if stub else os.environ["OPENAI_API_KEY"],
               SPRING_AI_OPENAI_BASE_URL=stub or "https://api.openai.com")
    if fault and stub:
        env["EVALUATION_FAULT"] = fault
    with TemporaryDirectory(dir=folder) as work, (folder/"app.log").open("w") as log:
        # 승인 대조 뒤 원본을 다시 빌드해도 검사한 사본만 컴파일한다.
        dest = Path(work).resolve()
        frozen_jar = copyfile(jar, dest / jar.name)
        source = copyfile(Path(__file__).with_name("EvaluationApp.java"), dest / "EvaluationApp.java")
        build = fingerprint(frozen_jar, source)
        if approved_build is not None and build != approved_build:
            raise ValueError("approved build changed")
        write(folder / "build.json", build)
        cp = compile_app(frozen_jar, dest, build)
        proc = subprocess.Popen(["java","-Xmx512m","-cp",cp,"evaluation.EvaluationApp"],
                                cwd=work, env=env, stdout=log, stderr=subprocess.STDOUT)
        try:
            for _ in range(600):
                if proc.poll() is not None:
                    raise RuntimeError(f"startup failed: {folder}/app.log")
                if (folder/"ready").exists():
                    if (folder/"ready").read_text() != str(version):
                        raise ValueError("dictionary version mismatch")
                    yield build
                    return
                sleep(.1)
            raise TimeoutError("app startup")
        finally:
            proc.terminate()
            try:
                proc.wait(12)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
