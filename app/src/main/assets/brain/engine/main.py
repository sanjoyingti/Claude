#!/usr/bin/env python3
"""
Arin Brain, part 7: the engine itself. Runs inside Arin's Linux and answers only on this phone (127.0.0.1).

The app talks to it with a secret made fresh at every start. The harnesses talk to /h/<their own throwaway key>. The owner's
real API key is held in memory only: it is never written to the phone's storage and no harness ever gets it.
"""
import urllib.request
import shlex
import base64
import json
import os
import secrets
import signal
import subprocess
import sys
import threading
import time
import traceback
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hands as H
import host
import saver
import space
import team
import wire

VERSION = "1"


class Engine:
    def __init__(self, base, port):
        self.base, self.port = base, port
        os.makedirs(os.path.join(base, "chats"), exist_ok=True)
        self.hands, self.apis, self.lines, self.chats, self.lock = H.Hands(base, port), {}, {}, {}, threading.Lock()
        self.host = host.Host(lambda cwd: self.hands.env(saver.Line("own", "arin", 0, cwd, os.path.join(base, "own"), None, "", "shared", "", "", lambda e: None, None, ""), "/root", cwd))
        self.scores, self.days = self._read("scores.json", {}), self._read("usage.json", {})
        self.app, self.app_cv, self.app_done, self.traffic = [], threading.Condition(), {}, []

    def _read(self, name, other):
        try:
            return json.load(open(os.path.join(self.base, name)))
        except (OSError, ValueError):
            return other

    def _write(self, name, v):
        p = os.path.join(self.base, name)
        with open(p + ".tmp", "w") as f:
            json.dump(v, f)
        os.replace(p + ".tmp", p)

    def chat(self, cid):
        with self.lock:
            if cid not in self.chats:
                self.chats[cid] = team.Chat(cid, self.base)
            return self.chats[cid]

    def score(self, h, what):
        with self.lock:
            s = self.scores.setdefault(h, {})
            s[what] = s.get(what, 0) + 1
            self._write("scores.json", self.scores)

    def used(self, t, chat):
        with self.lock:
            d = self.days.setdefault(time.strftime("%Y-%m-%d"), {})
            for k, v in t.items():
                d[k] = round(d.get(k, 0) + v, 1)
            for k in sorted(self.days)[:-60]:
                del self.days[k]
            self._write("usage.json", self.days)
            self.traffic = (self.traffic + [{"at": int(time.time()), "chat": chat, **t}])[-200:]

    def spawn(self, cmd, line):
        """Runs one command of Arin's own small jobs, the same way a harness would."""
        return subprocess.Popen(["bash", "-c", cmd], cwd=line.cwd, env=self.hands.env(line, "/root", line.cwd), stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)

    # ---- things only the app can do (the phone, the browser, notes)

    def ask_app(self, args, key, cwd):
        line = self.lines.get(key)
        i = uuid.uuid4().hex[:8]
        with self.app_cv:
            self.app.append({"id": i, "args": args, "chat": getattr(line, "chat", ""), "cwd": cwd})
            self.app_cv.notify_all()
            end = time.time() + (6 * 3600 if args and args[0] in ("harness", "kit") else 180)
            while i not in self.app_done and time.time() < end:
                self.app_cv.wait(1)
            return self.app_done.pop(i, {"text": "Arin's screen did not answer. Open Arin and try again.", "bad": True})


class Door(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    e = None
    secret = ""

    def log_message(self, *a):
        pass

    def js(self, o, code=200):
        raw = json.dumps(o, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if n else b""
        enc = self.headers.get("Content-Encoding", "")
        if enc == "gzip":
            import gzip
            raw = gzip.decompress(raw)
        elif enc == "zstd":
            raw = subprocess.run(["zstd", "-dc"], input=raw, capture_output=True).stdout
        return raw

    def do_HEAD(self):
        self.send_response(200)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self):
        self.handle_any("GET")

    def do_POST(self):
        self.handle_any("POST")

    def do_DELETE(self):
        self.handle_any("DELETE")

    def handle_any(self, how):
        try:
            if self.path.startswith("/h/"):
                return self.harness(how)
            raw = self.body()
            if self.path.split("?")[0].rstrip("/") == "/mcp":
                return self.mcp(how, raw)
            if self.headers.get("X-Arin") != self.secret:
                return self.js({"error": "not allowed"}, 403)
            q = json.loads(raw) if raw else {}
            name = self.path.split("?")[0].strip("/").replace("/", "_")
            f = getattr(self, "do_" + name, None)
            if not f:
                return self.js({"error": "unknown: " + name}, 404)
            out = f(q)
            if out is not None:
                self.js(out)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except (RuntimeError, wire.ApiError, OSError, KeyError, ValueError) as x:
            try:
                self.js({"error": str(x) if not isinstance(x, KeyError) else f"missing: {x}"}, 400)
            except OSError:
                pass
        except Exception:
            traceback.print_exc()
            try:
                self.js({"error": traceback.format_exc(limit=2)[-400:]}, 500)
            except OSError:
                pass

    # ---------------------------------------------------------------- the new tools for Arin's own chat, as one small MCP server

    MCP_TOOL = {"name": "arin", "description": "The phone, Arin's browser, notes, web search and coding harnesses. cmd: help | web \"words\" | read <url> | open <url> | notes list | phone \"torch on\" | harness claude \"job\" (or codex, opencode, dsh, agy, brain, all).",
                "inputSchema": {"type": "object", "properties": {"cmd": {"type": "string"}}, "required": ["cmd"]}}

    def mcp(self, how, raw):
        if self.headers.get("Authorization") != "Bearer " + self.secret:
            return self.js({"error": "not allowed"}, 401)
        if how != "POST":
            return self.js({"error": "only POST"}, 405)
        q = json.loads(raw)
        m, i = q.get("method", ""), q.get("id")
        if i is None:
            self.send_response(202)
            self.send_header("Content-Length", "0")
            return self.end_headers()
        if m == "initialize":
            out = {"protocolVersion": (q.get("params") or {}).get("protocolVersion") or "2025-03-26", "capabilities": {"tools": {}}, "serverInfo": {"name": "arin-tools", "version": "1"}}
        elif m == "tools/list":
            out = {"tools": [self.MCP_TOOL]}
        elif m == "tools/call":
            cmd = str(((q.get("params") or {}).get("arguments") or {}).get("cmd") or "help").strip()
            try:
                a = shlex.split(cmd)
            except ValueError:
                a = cmd.split()
            a = a[1:] if a[:1] == ["arin"] else a
            if not a or a[0] == "help":
                with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "cli", "arin")) as f:
                    r = {"text": f.read().split('HELP = """', 1)[1].split('"""', 1)[0]}
            else:
                r = self.e.ask_app(a, "", "/root")
            out = {"content": [{"type": "text", "text": str(r.get("text", ""))[:60_000]}], "isError": bool(r.get("bad"))}
        elif m == "ping":
            out = {}
        else:
            return self.js({"jsonrpc": "2.0", "id": i, "error": {"code": -32601, "message": "not here: " + m}})
        return self.js({"jsonrpc": "2.0", "id": i, "result": out})

    def do_mcp_test(self, q):
        """Which tools a server has. Works for a web address and for a program that is started here."""
        hello = {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": "Arin", "version": "1"}}}
        ready, ask = {"jsonrpc": "2.0", "method": "notifications/initialized"}, {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}}
        if q.get("url"):
            session = {}

            def send(o):
                h = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream", "User-Agent": "Arin", **session}
                if q.get("key"):
                    h["Authorization"] = "Bearer " + q["key"]
                with urllib.request.urlopen(urllib.request.Request(q["url"], json.dumps(o).encode(), h), timeout=30) as r:
                    if r.headers.get("Mcp-Session-Id"):
                        session["Mcp-Session-Id"] = r.headers["Mcp-Session-Id"]
                    if "id" not in o:
                        return None
                    if "event-stream" not in (r.headers.get("Content-Type") or ""):
                        return json.loads(r.read() or b"{}")
                    for row in r:
                        if row.startswith(b"data:"):
                            j = json.loads(row[5:])
                            if j.get("id") == o["id"]:
                                return j
            send(hello)
            send(ready)
            j = send(ask)
        else:
            env = {**os.environ, "PATH": os.path.join(self.e.hands.bin, "node", "bin") + ":" + os.environ.get("PATH", "")}
            p = subprocess.Popen(shlex.split(q["command"]), stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, env=env, start_new_session=True)
            stop = threading.Timer(120, p.kill)
            stop.start()
            try:
                j = None
                for o in (hello, ready, ask):
                    p.stdin.write(json.dumps(o) + "\n")
                    p.stdin.flush()
                    while "id" in o:
                        row = p.stdout.readline()
                        if not row:
                            raise RuntimeError("The program closed without an answer")
                        try:
                            j = json.loads(row)
                        except ValueError:
                            continue
                        if j.get("id") == o["id"]:
                            break
            finally:
                stop.cancel()
                p.kill()
        if (j or {}).get("error"):
            raise RuntimeError(str(j["error"].get("message")))
        return {"tools": [{"name": t.get("name"), "about": (t.get("description") or "")[:160]} for t in ((j or {}).get("result") or {}).get("tools") or []]}

    # ---------------------------------------------------------------- the harnesses

    def harness(self, how):
        _, _, key, rest = (self.path.split("/", 3) + [""])[:4]
        raw = self.body()
        line, p = self.e.lines.get(key), rest.split("?")[0]
        if not line:
            return self.js({"error": {"message": "This job is over", "type": "invalid_request_error"}}, 401)
        fmt = wire.format_of("/" + p) if how == "POST" else None
        if p.endswith("count_tokens") or "countTokens" in p:
            return self.js({"input_tokens": len(raw) // 4, "totalTokens": len(raw) // 4})
        if fmt:
            line.answer(self, fmt, json.loads(raw))
            return None
        if "v1beta/models" in p or "models/" in p:
            name = p.rsplit("models", 1)[1].strip("/").split(":")[0]
            one = {"name": "models/" + (name or "arin"), "displayName": "Arin", "inputTokenLimit": 1_000_000, "outputTokenLimit": 64_000, "supportedGenerationMethods": ["generateContent", "streamGenerateContent", "countTokens"]}
            return self.js(one if name else {"models": [one]})
        if p.endswith("models"):
            return self.js({"object": "list", "data": [{"id": "arin", "object": "model", "owned_by": "arin"}], "models": []})
        return self.js({"error": {"message": "not here"}}, 404)

    # ---------------------------------------------------------------- the app: chats

    def do_health(self, q):
        return {"ok": True, "version": VERSION, "pid": os.getpid()}

    def do_config(self, q):
        self.e.apis = {a["id"]: a for a in q.get("apis", [])}
        return {"ok": True}

    def do_run(self, q):
        c = self.e.chat(q["chat"])
        if q.get("apis"):
            self.e.apis.update({a["id"]: a for a in q["apis"]})
        with self.e.lock:
            if c.run and c.run.is_alive():
                raise RuntimeError("This chat is still working")
            c.run = team.Run(c, q, self.e)
        seq = c.seq
        c.run.start()
        return {"run": c.run.id, "from": seq}

    def do_events(self, q):
        c = self.e.chat(q["chat"])
        ev, n = c.since(int(q.get("from", 0)), min(float(q.get("wait", 20)), 50))
        return {"events": ev, "next": n, "busy": bool(c.run and c.run.is_alive())}

    def do_stop(self, q):
        c = self.e.chat(q["chat"])
        if c.run:
            c.run.halt_one(int(q["n"])) if q.get("n") else c.run.halt_all()
        return {"ok": True}

    def do_enough(self, q):
        c = self.e.chat(q["chat"])
        if c.run:
            c.run.enough = True
        return {"ok": True}

    def do_answer(self, q):
        self.e.chat(q["chat"]).answers[q["id"]] = (q.get("answer", "no"), q.get("note", ""))
        return {"ok": True}

    def do_steer(self, q):
        """A word from the owner while the work goes on: every harness at work gets it with its next step."""
        c, n = self.e.chat(q["chat"]), 0
        for x in (c.run.lines if c.run else []):
            if x.n and not x.finished and not x.stop:
                x.added.append(q["text"])
                n += 1
        c.emit({"t": "steer", "d": q["text"], "reached": n})
        return {"reached": n}

    def do_pick(self, q):
        """Another harness's result instead of the one that was used."""
        c = self.e.chat(q["chat"])
        at, base, project = c.state["tries"].get(q["hand"]), c.state["base"], q.get("project") or os.path.join(c.home, "work")
        if not at:
            raise RuntimeError("That result is not kept any more")
        sp = space.Space(project, c.home)
        sp.back(base)
        done, clash = sp.join(base, [at])
        c.emit({"t": "applied", "hand": q["hand"], "files": done, "clash": clash})
        self.e.score(q["hand"], "pick")
        return {"files": done}

    def do_undo(self, q):
        c = self.e.chat(q["chat"])
        files = space.Space(q.get("project") or os.path.join(c.home, "work"), c.home).back(q["to"])
        c.emit({"t": "undone", "to": q["to"], "files": files})
        c.note("The owner took the last change back.")
        return {"files": files}

    def do_points(self, q):
        c = self.e.chat(q["chat"])
        return {"points": space.Space(q.get("project") or os.path.join(c.home, "work"), c.home).points()}

    def do_diff(self, q):
        c = self.e.chat(q["chat"])
        sp = space.Space(q.get("project") or os.path.join(c.home, "work"), c.home)
        a, b = q.get("from") or c.state["base"], q.get("to") or (c.state["tries"].get(q["hand"]) if q.get("hand") else None)
        return {"diff": sp.diff(a, b), "files": sp.changed(a, b)}

    def do_notes(self, q):
        c = self.e.chat(q["chat"])
        if "lines" in q:
            c.state["notes"] = q["lines"]
            c.save()
        return {"lines": c.state["notes"]}

    def do_forget(self, q):
        """A chat was deleted in the app: its hidden history and copies go too. The project itself stays."""
        c = self.e.chat(q["chat"])
        if c.run:
            c.run.halt_all()
        with self.e.lock:
            self.e.chats.pop(q["chat"], None)
        import shutil
        if os.path.dirname(c.home) == os.path.join(self.e.base, "chats"):
            shutil.rmtree(c.home, ignore_errors=True)
        return {"ok": True}

    # ---------------------------------------------------------------- harnesses

    def do_hands(self, q):
        return {"hands": self.e.hands.list(), "scores": self.e.scores}

    def do_install(self, q):
        h, c = q["hand"], self.e.chat("_install")
        with self.e.lock:
            if getattr(self.e, "installing", None):
                raise RuntimeError(f"{H.NAMES[self.e.installing]} is being installed. One at a time.")
            self.e.installing = h

        def say(s):
            c.emit({"t": "log", "hand": h, "d": s})
            if not s.startswith("%") and "files fetched" not in s:
                print(f"install {h}: {s}", flush=True)  # the engine's log, to look at when an install does not work

        def go():
            try:
                self.e.hands.install(h, say, bool(q.get("newest")))
                c.emit({"t": "installed", "hand": h})
            except Exception as x:
                print(f"install {h}: {x}", flush=True)
                c.emit({"t": "failed", "hand": h, "d": str(x)[:400]})
            finally:
                self.e.installing = None
        seq = c.seq
        threading.Thread(target=go, daemon=True).start()
        return {"from": seq}

    def do_remove(self, q):
        self.e.hands.remove(q["hand"])
        return {"ok": True}

    def do_models(self, q):
        return {"models": wire.models(q["api"])}

    def do_think(self, q):
        """One plain question to the owner's API, for small jobs of the app itself (a theme, a title, a translation)."""
        out, use = "", (0, 0, 0)
        for p in wire.ask_any(q["api"], q["model"], q.get("system", ""), [{"role": "user", "text": q["text"], "images": [(i["mime"], i["data"]) for i in q.get("images") or []]}], [], {"max": q.get("max"), "effort": q.get("effort")}):
            if p[0] == "text":
                out += p[1]
            elif p[0] == "usage":
                use = p[1:]
        self.e.used({"requests": 1, "kb": round(len(q["text"]) / 1024, 1), "in": use[0], "out": use[1], "cached": use[2]}, "")
        return {"text": out}

    def do_usage(self, q):
        return {"days": self.e.days, "last": self.e.traffic[-100:], "scores": self.e.scores}

    # ---------------------------------------------------------------- terminals, commands, search

    def do_term_open(self, q):
        t = self.e.host.open(q.get("cmd", ""), q.get("cwd") or "/root", int(q.get("cols", 80)), int(q.get("rows", 24)), q.get("name", ""))
        return {"id": t.id}

    def do_term_list(self, q):
        return {"terms": [{"id": t.id, "name": t.name, "cwd": t.cwd, "open": t.code is None} for t in list(self.e.host.terms.values())]}

    def do_term_read(self, q):
        t = self.e.host.terms.get(q["id"])
        if not t:
            return {"gone": True}
        b, n = t.read(int(q.get("from", 0)), min(float(q.get("wait", 20)), 50))
        return {"data": base64.b64encode(b).decode(), "next": n, "code": t.code}

    def do_term_write(self, q):
        self.e.host.terms[q["id"]].write(base64.b64decode(q["data"]))
        return {"ok": True}

    def do_term_size(self, q):
        self.e.host.terms[q["id"]].size(int(q["cols"]), int(q["rows"]))
        return {"ok": True}

    def do_term_close(self, q):
        t = self.e.host.terms.pop(q["id"], None)
        if t:
            t.close()
        return {"ok": True}

    def do_job_run(self, q):
        return {"id": self.e.host.run(q["cmd"], q.get("cwd") or "/root", q.get("name", "")).id}

    def do_job_list(self, q):
        return {"jobs": [j.row() for j in reversed(list(self.e.host.jobs.values()))]}

    def do_job_read(self, q):
        j = self.e.host.jobs.get(q["id"])
        if not j:
            return {"gone": True}
        s, n = j.read(int(q.get("from", 0)), min(float(q.get("wait", 20)), 50))
        return {"text": s, "next": n, **j.row()}

    def do_job_stop(self, q):
        if q["id"] in self.e.host.jobs:
            self.e.host.jobs[q["id"]].stop()
        return {"ok": True}

    def do_sh(self, q):
        t = float(q.get("timeout", 60))
        code, out = space.sh(q["cmd"], q.get("cwd") or "/root", t, self.e.host.env(q.get("cwd") or "/root"))
        return {"code": code, "out": out[-400_000:]}

    def do_find(self, q):
        return host.find(q["root"], q["text"], q.get("regex"), q.get("case"), q.get("word"))

    def do_replace(self, q):
        return {"done": host.replace(q["root"], q["text"], q.get("new", ""), q.get("regex"), q.get("case"), q.get("word"), q.get("only"))}

    def do_tests(self, q):
        return {"tests": space.quick_tests(q["root"], 600)}

    # ---------------------------------------------------------------- the `arin` command

    def do_cli(self, q):
        a, key = q["args"], q.get("key", "")
        if a[0] == "ask" and len(a) > 1:
            line = self.e.lines.get(key)
            c = next((c for c in list(self.e.chats.values()) if c.run and line in c.run.lines), None)
            if c:
                ans, note = c.ask("question", a[1], options=a[2:], body=H.NAMES.get(line.hand, "Arin"))
                return {"text": note or ans}
        return self.e.ask_app(a, key, q.get("cwd", ""))

    def do_app_wait(self, q):
        with self.e.app_cv:
            end = time.time() + min(float(q.get("wait", 25)), 50)
            while not self.e.app and time.time() < end:
                self.e.app_cv.wait(max(0.05, end - time.time()))
            out, self.e.app = self.e.app, []
        return {"do": out}

    def do_app_done(self, q):
        with self.e.app_cv:
            self.e.app_done[q["id"]] = {"text": q.get("text", ""), "bad": bool(q.get("bad"))}
            self.e.app_cv.notify_all()
        return {"ok": True}

    def do_quit(self, q):
        self.js({"ok": True})
        threading.Thread(target=shut, args=(self.e,), daemon=True).start()


def shut(e):
    for c in list(e.chats.values()):
        if c.run:
            c.run.halt_all()
    e.host.close_all()
    time.sleep(0.3)
    os._exit(0)


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 64


def main():
    base = os.environ.get("ARIN_BRAIN", "/root/.arin/brain")
    os.makedirs(base, exist_ok=True)
    want = int(sys.argv[1]) if len(sys.argv) > 1 else 8770
    for port in [want] + list(range(8771, 8787)) + [0]:
        try:
            s = Server(("127.0.0.1", port), Door)
            break
        except OSError:
            continue
    Door.secret = secrets.token_hex(24)
    Door.e = Engine(base, s.server_address[1])
    door = os.path.join(base, "door")
    fd = os.open(door + ".tmp", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        f.write(f"{s.server_address[1]} {Door.secret}")
    os.replace(door + ".tmp", door)
    signal.signal(signal.SIGTERM, lambda *a: threading.Thread(target=shut, args=(Door.e,), daemon=True).start())
    s.serve_forever()


if __name__ == "__main__":
    main()
