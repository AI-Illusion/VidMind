"""Black-box exercise against the packaged app. Only paid inference is replaced."""
import hashlib
import json
import os
import secrets
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

BASE = "http://127.0.0.1:9090"
FACT = "项目会议决定延期发布"
SEEN = set()
DRAFTS = []


def complete(request):
    prompt = request["messages"][-1]["content"]
    if "结合原始证据审校" in prompt:
        return "原文决定延期，请更正草稿。"
    if "segmentSummary" in prompt:
        return {"segmentSummary": FACT, "keywords": ["会议", "延期"]}
    if "semanticQuery" in prompt:
        return {"semanticQuery": "延期发布", "keywords": ["延期"], "visualKeywords": []}
    return {"answer": FACT}


def model_delta(request):
    tools = {x["function"]["name"] for x in request.get("tools", [])}
    prompt = request["messages"][-1]["content"]
    if "searchKnowledgeBase" in tools:
        return {"content": FACT + " [E1]"}
    if "finish" not in tools or "本次为追问" in str(request["messages"]):
        content = FACT if "finish" in tools else complete(request)
        return {"content": content if isinstance(content, str) else json.dumps(content, ensure_ascii=False)}
    if "已写章节 []" in prompt:
        name, claim = "writeSection", "项目会议决定按期发布"
    elif "reviewSection 原文决定延期" not in prompt:
        name, claim = "reviewSection", None
    elif "reviseSection 已保存" not in prompt:
        name, claim = "reviseSection", FACT
    else:
        name, claim = "finish", None
    args = {"id": "meeting"}
    if claim:
        DRAFTS.append(claim)
        args.update(heading="会议决定", body=claim+" [E1-S1]", citations=json.dumps([dict(id="E1-S1",claim=claim)],ensure_ascii=False))
    if name == "finish":
        args = {"title": "会议纪要", "uncertainty": ""}
    assert name in tools
    return {"tool_calls": [{"index": 0, "id": "fixture-call", "type": "function",
                             "function": {"name": name, "arguments": json.dumps(args, ensure_ascii=False)}}]}


class Models(BaseHTTPRequestHandler):
    def do_POST(self):
        payload = self.rfile.read(int(self.headers["Content-Length"]))
        SEEN.add(self.path)
        if self.path == "/transcribe":
            data = {"text": FACT}
        elif self.path == "/api/v1/services/rerank/text-rerank/text-rerank":
            docs = json.loads(payload)["input"]["documents"]
            data = {"output":{"results": [{"index": i, "relevance_score": 0.5} for i in range(len(docs))]}}
        elif self.path == "/v1/chat/completions" and json.loads(payload).get("model") == "qwen3.7-flash":
            data = {"choices": [{"message": {"content": "<NO_TEXT>"}}]}
        elif self.path == "/v1/embeddings":
            data = {"data": [{"index": 0, "embedding": [0.1, 0.8, 0.2]}]}
        else:
            delta = model_delta(json.loads(payload))
            reason = "tool_calls" if "tool_calls" in delta else "stop"
            parts = [{"index": 0, "delta": {"role": "assistant", **delta}},
                     {"index": 0, "delta": {}, "finish_reason": reason}]
            chunks = []
            for part in parts:
                item = {"id": "fixture", "object": "chat.completion.chunk", "model": "fixture",
                        "created": int(time.time()), "choices": [part]}
                if "finish_reason" in part:
                    item["usage"] = {"prompt_tokens": 80, "completion_tokens": 40, "total_tokens": 120}
                chunks.append("data: " + json.dumps(item, ensure_ascii=False))
            body = ("\n\n".join(chunks) + "\n\ndata: [DONE]\n\n").encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        body = json.dumps(data).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def api(path, method="GET", body=None, *, file=None, **params):
    headers = {"Authorization": "Bearer " + token} if token else {}
    if path == "/analysis/ai":
        headers["traceparent"] = "00-" + "c" * 32 + "-" + "d" * 16 + "-01"
    if body is not None:
        headers["Content-Type"] = "application/json"
        body = json.dumps(body).encode()
    if file is not None:
        headers["Content-Type"] = "multipart/form-data; boundary=partBoundary"
        body = (b'--partBoundary\r\nContent-Disposition: form-data; name="file"; filename="video.mp4"\r\n'
                b'Content-Type: video/mp4\r\n\r\n' + file + b'\r\n--partBoundary--\r\n')
    url = BASE + path + "?" + urllib.parse.urlencode(params)
    print(method, path)
    with urllib.request.urlopen(urllib.request.Request(url, body, headers, method=method), timeout=95) as response:
        if path.endswith("-events"):
            for line in response:
                if line.startswith(b"data:"):
                    event = json.loads(line[5:])
                    print("event", event.get("stage"), event.get("sequence"))
                    if event["state"] == "FAILED":
                        raise AssertionError(event["message"])
                    if event["state"] == "COMPLETED":
                        return event
            raise AssertionError("no terminal event")
        if path.endswith("download"):
            return response.read()
        data = json.load(response)
        assert data["code"] == 0, data["message"]
        return data.get("data")


def wait_ready():
    for _ in range(100):
        if process.poll() is not None:
            raise RuntimeError("server exited before readiness")
        try:
            with urllib.request.urlopen(BASE + "/ready", timeout=4) as response:
                if response.status == 200:
                    return
        except OSError:
            time.sleep(1)
    raise TimeoutError("server not ready")


def docker(*args):
    return subprocess.run(["docker", "compose", *args], check=True, timeout=90)


def runs():
    result = subprocess.run(
        ["docker", "compose", "exec", "-T", "mysql", "sh", "-c",
         'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" -N -B "$MYSQL_DATABASE"'],
        input="SELECT run_id FROM analysis_runs;", capture_output=True, text=True,
        check=True, timeout=15)
    return result.stdout.splitlines()


def scrape():
    req = urllib.request.Request(BASE + "/ops/metrics", headers={"Authorization": "Bearer " + os.environ["METRICS_TOKEN"]})
    with urllib.request.urlopen(req, timeout=5) as response:
        return dict(line.split() for line in response.read().decode().splitlines() if not line.startswith("#"))


def exercise():
    global token, process
    wait_ready()
    account = {"username": "integration", "nickname": "Test", "password": secrets.token_hex(12)}
    api("/user/register", "POST", account)
    token = api("/user/login", "POST", account)["token"]
    video = Path("sample.mp4").read_bytes()
    digest = hashlib.sha256(hashlib.sha256(video).digest()).hexdigest()
    session = api("/media/init-upload", "POST", filename="sample.mp4", totalChunks=1,
                  fingerprint=digest, size=len(video))
    for _ in range(2):
        api("/media/upload-chunk", "POST", uploadId=session, chunkIndex=0, totalChunks=1, file=video)
    assert api("/media/upload-status", uploadId=session, fingerprint=digest) == [0]
    media = api("/media/complete-upload", "POST", uploadId=session)["id"]
    assert media == api("/media/complete-upload", "POST", uploadId=session)["id"]
    assert len(api("/media/list")) == 1
    assert api("/media/playback", id=media)
    assert len(api("/analysis/download", id=media)) > 100
    api("/analysis/transcribe", "POST", id=media)
    assert FACT in api("/analysis/transcription-events", id=media)["result"]
    goal = {"id": media, "goal": "会议决定"}
    docker("stop", "-t", "5", "rmqbroker")
    try:
        api("/analysis/ai", "POST", **goal)
        assert api("/analysis/analysis-status", **goal)["state"] in ("QUEUED", "PROCESSING")
        assert int(scrape()["vidmind_dispatch_errors_total"]) > 0
        pending = runs()
        assert len(pending) == 1
        process.terminate()
        process.wait(timeout=65)
        assert runs() == pending
    finally:
        docker("start", "rmqbroker")
    process = subprocess.Popen(command, stdout=log, stderr=log)
    wait_ready()
    assert FACT in api("/analysis/analysis-events", **goal)["result"]
    assert api("/analysis/analysis-status", **goal)["state"] == "COMPLETED"
    assert api("/analysis/agent-plan", **goal)["tasks"]
    assert DRAFTS == ["项目会议决定按期发布", FACT], DRAFTS
    evaluation = api("/analysis/agent-evaluation", **goal)
    assert evaluation["structuredValid"] and evaluation["citationMatchRate"] == 1
    # SSE is published before the worker releases its record and lock.
    for _ in range(50):
        if not runs():
            break
        time.sleep(0.1)
    else:
        raise AssertionError("completed run retained after publication")
    trace = api("/analysis/agent-trace", **goal)
    assert trace["traceId"] and trace["distributedTraceId"] == "c" * 32
    assert trace["counters"]["inputTokensReported"] >= 80
    try:
        urllib.request.urlopen(BASE + "/ops/metrics", timeout=5)
        raise AssertionError("metrics must require authentication")
    except urllib.error.HTTPError as exc:
        assert exc.code == 401
    assert int(scrape()["vidmind_model_tokens_total"]) > 0
    assert trace["counters"]["action.reviewSection"] == 1 and trace["counters"]["action.reviseSection"] == 1
    assert api("/analysis/evidence-search", id=media, query="延期发布")
    assert FACT in api("/analysis/evidence-detail", id=media, startMs=0)["transcript"]
    scope = "|".join((os.getenv("EMBEDDING_BASE_URL", os.environ["DASHSCOPE_BASE_URL"]),
                      os.environ["EMBEDDING_MODEL"], os.environ["EMBEDDING_REVISION"]))
    collection = os.environ["QDRANT_COLLECTION"] + "_" + hashlib.sha256(scope.encode()).hexdigest()[:16]
    vector = urllib.request.Request(os.environ["QDRANT_URL"] + "/collections/" + collection,
                                    headers={"api-key": os.environ["QDRANT_API_KEY"]})
    with urllib.request.urlopen(vector, timeout=5) as response:
        assert json.load(response)["result"]["points_count"] > 0
    query = {"question": "延期发布", "mediaIds": [media]}
    assert api("/analysis/kb/search", "POST", query)[0]["mediaId"] == media
    kb = api("/analysis/kb/ask", "POST", query)
    assert kb["hits"][0]["mediaId"] == media and "[E1 · " in kb["answer"], kb
    assert api("/analysis/documents", **goal)["versions"]
    feedback = {"mediaId": media, "goal": goal["goal"], "rating": 1}
    api("/analysis/agent-feedback", "POST", feedback)
    assert api("/analysis/agent-feedback", id=media)
    api("/analysis/agent-revise", "POST", {**feedback, "correctedTasks": ["核对发布日期"]})
    assert FACT in api("/analysis/analysis-events", **goal)["result"]
    assert FACT in api("/analysis/follow-up", "POST", {**goal, "question": "发布计划如何"})
    assert {"/transcribe", "/v1/embeddings", "/v1/chat/completions",
            "/api/v1/services/rerank/text-rerank/text-rerank"} <= SEEN
    api("/media/delete", "DELETE", id=media)
    assert not api("/media/list")
    api("/user/logout", "POST")
    print("PASS: upload, broker outage, process restart, replay, false claim correction, SSE, vector search, revision, deletion")


if __name__ == "__main__":
    token = ""
    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=s=320x240:r=10",
                    "-f", "lavfi", "-i", "sine=frequency=440", "-t", "63", "-c:v", "mpeg4",
                    "-c:a", "aac", "sample.mp4"], check=True)
    models = ThreadingHTTPServer(("127.0.0.1", 18997), Models)
    threading.Thread(target=models.serve_forever, daemon=True).start()
    agent = "-javaagent:" + os.environ["JACOCO_AGENT"] + "=includes=com.example.server.*,append=true,destfile=" + os.environ["COVERAGE"]
    with open("server.log", "wb") as log:
        command = ["java", agent, "-jar", sys.argv[1]]
        process = subprocess.Popen(command, stdout=log, stderr=log)
        try:
            exercise()
        except Exception:
            for line in Path("server.log").read_text(errors="replace").splitlines()[-180:]:
                if "WARN" in line or "ERROR" in line or "Caused by:" in line or "Exception" in line:
                    print(line.split("?")[0][:350])
            raise
        finally:
            process.terminate()
            process.wait(timeout=65)
            models.shutdown()
