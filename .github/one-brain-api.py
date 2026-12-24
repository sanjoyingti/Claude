#!/usr/bin/env python3
"""A stand-in for a Custom API, only for the test of the new pages on GitHub's Android emulator (one-brain-test.yml).
It speaks the OpenAI format. The "model" follows a script for a few sentences, so the test is the same every time and costs
nothing. It is not part of the app."""
import json, re, sys, threading, time, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LOG = open(sys.argv[2], "a") if len(sys.argv) > 2 else sys.stdout
SHELLS = ["bash", "shell_command", "exec_command", "run_command", "run_shell_command", "shell", "terminal"]
PAGE = ('<!doctype html>\n<html lang="en">\n<head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Weather</title><link rel="stylesheet" href="style.css"></head>\n<body><h1>Weather</h1><main id="days"></main><script src="app.js"></script></body>\n</html>\n')
CSS = "body { margin: 0; padding: 24px; font: 18px system-ui; background: #e8f3ff; color: #12263a; }\nmain { display: grid; gap: 10px; }\narticle { background: white; border-radius: 16px; padding: 14px 18px; display: flex; justify-content: space-between; }\n"
JS = 'const days = [\n  { name: "Mon", high: 19, low: 11 },\n  { name: "Tue", high: 21, low: 12 },\n  { name: "Wed", high: 18, low: 10 },\n  { name: "Thu", high: 17, low: 9 },\n  { name: "Fri", high: 20, low: 11 },\n  { name: "Sat", high: 23, low: 13 },\n  { name: "Sun", high: 22, low: 12 },\n];\nfor (const day of days) {\n  const card = document.createElement("article");\n  card.innerHTML = `<b>${day.name}</b><span>${day.high}° / ${day.low}°</span>`;\n  document.querySelector("#days").append(card);\n}\n'
TEST = 'import re, unittest\n\n\nFAULTS = [0]


class WeatherTest(unittest.TestCase):\n    def test_seven_days(self):\n        self.assertEqual(len(re.findall(r"name:", open("app.js").read())), 7)\n\n    def test_page_opens_on_a_phone(self):\n        self.assertIn("width=device-width", open("index.html").read())\n\n\nif __name__ == "__main__":\n    unittest.main()\n'
LOGIN = 'class Login:\n    def __init__(self):\n        self.password = ""\n\n    def turn(self):\n        self.__init__()\n'
FIX = {"claude": [{"path": "login.py", "old": "        self.__init__()\n", "new": "        saved = self.password\n        self.__init__()\n        self.password = saved\n"}, {"path": "notes.md", "new": "The box was built again when the phone turned.\n"}, {"path": "state.py", "new": "KEEP = True\n"}],
       "codex": [{"path": "login.py", "old": "        self.__init__()\n", "new": "        pass\n"}], "opencode": [{"path": "login.py", "old": 'self.password = ""', "new": 'self.password = "x"'}],
       "dsh": [{"path": "login.py", "old": "        self.__init__()\n", "new": "        return\n"}, {"path": "odd_cases.md", "new": "Turn twice.\n"}], "agy": [{"path": "login.py", "old": "        self.__init__()\n", "new": "        self.password = self.password\n"}, {"path": "screen.md", "new": "ok\n"}]}
WAYS = {"cause to the change": "claude", "smallest change": "codex", "obvious thing quickly": "opencode", "odd inputs": "dsh", "person who uses it": "agy"}
MINI = '''<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Water</title><meta name="mark" content="W"><meta name="color" content="#1B66B0"><meta name="description" content="Counts the glasses of water you drink."><style>body{font:20px system-ui;text-align:center;padding:40px;color-scheme:light dark}button{font:inherit;min-height:56px;padding:0 28px;border:0;border-radius:28px;background:#1b66b0;color:#fff}</style></head><body><h1 id="n">0</h1><p>glasses today</p><button id="b">Drink one</button><script>let n=Number(Arin.load("n")||0);const s=()=>document.querySelector("#n").textContent=n;s();document.querySelector("#b").onclick=()=>{n++;Arin.save("n",String(n));s()}</script></body></html>'''


END = ("\n\n**What I made — in plain English:** A page that shows the weather of the next seven days, one card for each day, large enough to read on a phone.\n\n**Suggestions:**\n1. Show the rain too.\n2. Use the town you are in.\n3. Add a dark look for the night.\nTell me a number and I make it.\n\n"
       "**Summary — what I did:** I made the page and tried it. Everything I tried works.\n\n**What to do next:** Open the page and tell me what you want different.")


def words(c):
    return c if isinstance(c, str) else "\n".join(p.get("text", "") for p in (c or []) if isinstance(p, dict))


def steps_for(job):
    low = job.lower()
    if "login" in low and "turn" in low:
        who = next((h for w, h in WAYS.items() if w in job), "claude")
        return [{"cmd": "cat login.py test_login.py"}, {"edits": FIX[who], "then": "python3 -m unittest -q test_login 2>&1 | tail -3"}, {"text": {"claude": "The password box was built again when the phone turned. Now it keeps its text.", "codex": "Turning the phone no longer empties the box. One line changed.", "opencode": "I gave the box a starting text.", "dsh": "Turning does nothing to the box any more, also twice in a row.", "agy": "The box keeps what was typed."}[who]}]
    if "check" in low and "weather" in low:
        return [{"edits": [{"path": "test_page.py", "new": TEST}], "then": "python3 -m unittest -v test_page 2>&1 | tail -6"}, {"text": "Two tests pass: seven days are shown, and the page fits a phone."}]
    if "seven day" in low or "7-day" in low:
        return [{"edits": [{"path": "index.html", "new": PAGE}, {"path": "style.css", "new": CSS}, {"path": "app.js", "new": JS}]}, {"text": "I built the page in three files: index.html, style.css and app.js. It shows seven days."}]
    if "two steps" in low:
        return [{"cmd": "echo first; sleep 4"}, {"cmd": "echo second"}, {"text": "Both steps are done."}]
    if "ready.txt" in low:
        return [{"cmd": "printf ready > ready.txt && cat ready.txt"}, {"text": "Done. The file says ready."}]
    if "phone" in low and "battery" in low:
        return [{"cmd": "arin battery && arin notes add 'Buy milk' && arin notes list"}, {"text": "I looked at the battery and kept a note."}]
    if "slow" in low:
        return [{"cmd": "for i in $(seq 1 60); do echo step $i; sleep 1; done"}, {"text": "The slow work is done."}]
    if "ask me" in low:
        return [{"cmd": "arin ask 'Celsius or Fahrenheit?' Celsius Fahrenheit"}, {"text": "Thank you, I will use that."}]
    return [{"text": "Done: " + job[-60:]}]


def think(q):
    m, names = q["messages"], {t["function"]["name"]: t["function"] for t in q.get("tools") or []}
    system, users = "\n".join(words(x.get("content")) for x in m if x["role"] == "system"), [words(x.get("content")) for x in m if x["role"] == "user"]
    last = users[-1] if users else ""
    asked = "Summary — what I did" in system or "Summary — what I did" in last
    if "From the facts alone" in system:
        return "text", END.strip()
    if any("read the earlier picture" in u.lower() for u in users[-3:]):
        t = "\n".join(words(x.get("content")) for x in m); i = t.find("ALL TEXT IN THE PICTURE")
        return "text", "It says: " + (t[i + 24:i + 160] if i >= 0 else "nothing reached me")
    if last.startswith("Translate these texts"):
        return "text", json.dumps(["ß " + w for w in json.loads(last[last.rindex("\n[") + 1:])], ensure_ascii=False)
    if "one complete small app" in system:
        return "text", MINI
    if "colour theme" in last:
        return "text", '{"name":"Dusk Forest","dark":true,"bg":"#0D1712","accent":"#8FD694","second":"#F2B880"}'
    if "delegate" in names:
        if last.startswith("RESULTS"):
            return "text", "The weather page is ready.\n\n- `index.html` shows seven days, each on its own card.\n- Codex wrote two tests, and both pass.\n\nNext: open the page, or tell me your town and I will add real numbers." + (END if asked else "")
        low = last.lower()
        if "weather site" in low:
            jobs = [{"to": "Claude Code", "job": "Build a one-page weather site with a seven day forecast in index.html, style.css and app.js. It must work on a phone."}, {"to": "Codex", "job": "Check the weather page: write test_page.py with tests for seven days and for phones, and run them."}]
        elif "battery" in low:
            jobs = [{"to": "Arin", "job": "Look at the phone's battery and keep the note Buy milk."}]
        elif "slow" in low:
            jobs = [{"to": "Arin", "job": "Do the slow work."}]
        elif "ask me" in low:
            jobs = [{"to": "Arin", "job": "Ask me which unit to use."}]
        elif "maths" in low:
            return "text", "The area of a circle is $A = \\pi r^2$.\n\n$$\\int_0^1 x^2\\,dx = \\frac{1}{3}$$\n\n```mermaid\ngraph LR\n  You --> Brain --> Codex\n  Brain --> Claude\n```\n\n| Planet | Moons |\n|---|---|\n| Earth | 1 |\n| Mars | 2 |\n\n```python\ndef area(r: float) -> float:\n    return 3.14159 * r ** 2  # square units\n```"
        else:
            return "text", "Hello! I am **Arin**. Tell me what to make, and I will give the work to the harness that suits it."
        return "tool", "delegate", json.dumps({"jobs": jobs})
    if "Rewrite the owner's request" in system or "clear job for coding agents" in system:
        return "text", last
    if "assistant in the owner's Android app" in system and not names:
        return "text", "Hello from your API. Linux is not needed for this answer."
    if "Several agents" in system:
        return "text", "All of them agree."
    # the newest job this script knows (harnesses put their own notes around it), and the tool results that came after it
    mine = [i for i, x in enumerate(m) if x["role"] == "user" and "TOOL RESULT" not in words(x.get("content"))]
    known = [i for i in mine if len(steps_for(words(m[i].get("content")))) > 1]
    at = known[-1] if known else mine[0] if mine else 0
    job = words(m[at].get("content"))
    todo, done = steps_for(job), len([x for x in m[at:] if x["role"] == "tool"])
    if "careful reviewer" in job:
        return "text", "OK"
    s = todo[min(done, len(todo) - 1)]
    if "text" in s:  # one job forgets the summary on purpose: then Arin has to add its own
        return "text", s["text"] + (END if asked and "ready.txt" not in job.lower() else "")
    if "edit" in names and "sh" in names:
        return ("tool", "edit", json.dumps(s)) if "edits" in s else ("tool", "sh", json.dumps(s))
    sh = next((names[n] for n in names if n.lower() in SHELLS), None)
    if not sh:
        return "text", "Nothing to do here."
    cmd = s.get("cmd") or ("python3 - <<'P'\nimport json\nfor e in json.loads(" + repr(json.dumps(s["edits"])) + "):\n    p = e['path']; o = e.get('old') or ''; t = open(p).read() if o else ''\n    open(p, 'w').write(t.replace(o, e['new']) if o else e['new'])\nP\n" + s.get("then", "true"))
    a, put = {}, False
    for k, v in sh["parameters"].get("properties", {}).items():
        t = v.get("type"); t = t[0] if isinstance(t, list) else t
        if not put and k.lower() in ("command", "cmd", "commandline", "script"):
            a[k], put = ["bash", "-lc", cmd] if t == "array" else cmd, True
        elif k in (sh["parameters"].get("required") or []):
            a[k] = v["enum"][0] if v.get("enum") else 10000 if t in ("integer", "number") else False if t == "boolean" else "step"
    return "tool", sh["name"], json.dumps(a)


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def js(self, code, o):
        b = json.dumps(o).encode()
        self.send_response(code); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)

    def do_GET(self):
        self.js(200, {"object": "list", "data": [{"id": "your-model"}, {"id": "your-fast-model"}]})

    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get("Content-Length") or 0)); q = json.loads(raw); time.sleep(0.6)
        if "the server has a fault" in raw.decode("utf8", "replace") and FAULTS[0] < 3:  # what Cloudflare answers when the server behind it fails
            FAULTS[0] += 1; b = json.dumps({"type": "https://developers.cloudflare.com/", "title": "Error 520: Web server is returning an unknown error", "status": 520}).encode()
            self.send_response(520); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b); return
        r = think(q)
        LOG.write(json.dumps({"t": round(time.time(), 1), "kb": round(len(raw) / 1024, 1), "kind": r[0], "tools": len(q.get("tools") or []), "says": r[1][:60]}) + "\n"); LOG.flush()
        n = sum(len(words(x.get("content"))) for x in q["messages"]) // 4; i = "c-" + uuid.uuid4().hex[:8]
        self.send_response(200); self.send_header("Content-Type", "text/event-stream"); self.send_header("Connection", "close"); self.end_headers(); self.close_connection = True

        def ev(d, f=None, **more):
            self.wfile.write(b"data: " + json.dumps({"id": i, "object": "chat.completion.chunk", "model": q["model"], "choices": [{"index": 0, "delta": d, "finish_reason": f}] if d is not None else [], **more}).encode() + b"\n\n"); self.wfile.flush()
        if r[0] == "text":
            for k in range(0, len(r[1]), 30):
                ev({"content": r[1][k:k + 30]}); time.sleep(0.01)
        else:
            ev({"tool_calls": [{"index": 0, "id": "call_" + uuid.uuid4().hex[:8], "type": "function", "function": {"name": r[1], "arguments": r[2]}}]})
        ev({}, "stop" if r[0] == "text" else "tool_calls")
        ev(None, usage={"prompt_tokens": n, "completion_tokens": len(r[-1]) // 4, "total_tokens": n + len(r[-1]) // 4, "prompt_tokens_details": {"cached_tokens": 0}})
        self.wfile.write(b"data: [DONE]\n\n")


ThreadingHTTPServer(("0.0.0.0", int(sys.argv[1])), H).serve_forever()
