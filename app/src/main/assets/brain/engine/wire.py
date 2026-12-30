"""
Arin Brain, part 1: the languages of the harnesses.

Every harness speaks its own format (Claude Code: Anthropic Messages, Codex: OpenAI Responses, OpenCode and DeepSeek
Harness: OpenAI chat, Antigravity: Gemini). Here each request becomes one plain form, goes to the owner's own API
(OpenAI or Anthropic format, one base URL, one key), and the answer goes back in the form that harness expects.
Standard library only; runs inside Arin's Linux on 127.0.0.1.

The plain form of a message: {"role": user|assistant|tool, "text": str, "images": [(mime, base64)],
"calls": [{"id", "name", "args": json text}], "call_id": id of the call a tool result answers}
"""
import socket
import http.client
import json
import re
import ssl
import threading
import time
import urllib.parse
import uuid

AGENT = "okhttp/4.12.0"  # the same identity as Arin's own chat: some services block unknown programs


class ApiError(Exception):
    def __init__(self, code, says):
        super().__init__(f"HTTP {code}: {says}" if code else says)
        self.code, self.says = code, says


def new_id(prefix):
    return prefix + uuid.uuid4().hex[:20]


# ------------------------------------------------------------------ harness -> plain form

def _parts(content):
    """Text and images of a content field (a string, or a list of parts in any of the formats)."""
    if content is None:
        return "", []
    if isinstance(content, str):
        return content, []
    text, images = [], []
    for p in content:
        if isinstance(p, str):
            text.append(p)
            continue
        t = p.get("type", "")
        if "text" in p and t in ("text", "input_text", "output_text", ""):
            text.append(p.get("text") or "")
        elif t == "image" and (p.get("source") or {}).get("type") == "base64":
            images.append((p["source"].get("media_type", "image/png"), p["source"].get("data", "")))
        elif t in ("image_url", "input_image"):
            u = p.get("image_url")
            u = u.get("url", "") if isinstance(u, dict) else (u or "")
            if u.startswith("data:") and ";base64," in u:
                images.append((u[5:].split(";")[0], u.split(";base64,", 1)[1]))
        elif t == "document":
            text.append("[a document was attached here]")
    return "\n".join(x for x in text if x), images


def from_anthropic(q):
    system = _parts(q.get("system"))[0]
    out = []
    for m in q.get("messages", []):
        c = m.get("content")
        blocks = [{"type": "text", "text": c}] if isinstance(c, str) else (c or [])
        if m.get("role") == "assistant":
            calls = [{"id": b["id"], "name": b["name"], "args": json.dumps(b.get("input") or {})} for b in blocks if b.get("type") == "tool_use"]
            out.append({"role": "assistant", "text": _parts([b for b in blocks if b.get("type") == "text"])[0], "calls": calls})
            continue
        rest = []
        for b in blocks:
            if b.get("type") == "tool_result":
                t, im = _parts(b.get("content"))
                out.append({"role": "tool", "text": t, "call_id": b.get("tool_use_id"), "bad": bool(b.get("is_error"))})
                if im:
                    rest.append({"role": "user", "text": "(the picture that tool returned)", "images": im})
            else:
                t, im = _parts([b])
                if t or im:
                    rest.append({"role": "user", "text": t, "images": im})
        if rest:
            out.append({"role": "user", "text": "\n".join(r["text"] for r in rest if r["text"]), "images": [i for r in rest for i in r.get("images", [])]})
    tools = [{"name": t["name"], "description": t.get("description", ""), "parameters": t["input_schema"]} for t in q.get("tools") or [] if t.get("input_schema")]
    return system, out, tools, {"max": q.get("max_tokens"), "stream": bool(q.get("stream"))}


def from_responses(q):
    system, out, tools = q.get("instructions") or "", [], []
    items = q.get("input") or []
    if isinstance(items, str):
        items = [{"type": "message", "role": "user", "content": items}]
    for it in items:
        t = it.get("type", "message")
        if t == "message":
            text, im = _parts(it.get("content"))
            role = it.get("role", "user")
            if role in ("developer", "system"):
                system += "\n\n" + text
            elif role == "assistant":
                out.append({"role": "assistant", "text": text, "calls": []})
            else:
                out.append({"role": "user", "text": text, "images": im})
        elif t in ("function_call", "custom_tool_call"):
            args = it.get("arguments") if t == "function_call" else json.dumps({"input": it.get("input", "")})
            call = {"id": it.get("call_id"), "name": it.get("name"), "args": args or "{}"}
            if out and out[-1]["role"] == "assistant":
                out[-1].setdefault("calls", []).append(call)
            else:
                out.append({"role": "assistant", "text": "", "calls": [call]})
        elif t in ("function_call_output", "custom_tool_call_output"):
            o = it.get("output")
            o = o.get("content", "") if isinstance(o, dict) else o
            out.append({"role": "tool", "text": _parts(o)[0], "call_id": it.get("call_id")})
    for t in q.get("tools") or []:
        if t.get("type") == "function":
            tools.append({"name": t["name"], "description": t.get("description", ""), "parameters": t.get("parameters") or {"type": "object", "properties": {}}})
        elif t.get("type") == "custom":
            tools.append({"name": t["name"], "description": t.get("description", ""), "custom": True,
                          "parameters": {"type": "object", "properties": {"input": {"type": "string"}}, "required": ["input"]}})
    return system.strip(), out, tools, {"max": q.get("max_output_tokens"), "stream": q.get("stream", True)}


def from_chat(q):
    system, out = [], []
    for m in q.get("messages", []):
        text, im = _parts(m.get("content"))
        r = m.get("role")
        if r in ("system", "developer"):
            system.append(text)
        elif r == "tool":
            out.append({"role": "tool", "text": text, "call_id": m.get("tool_call_id")})
        elif r == "assistant":
            calls = [{"id": c["id"], "name": c["function"]["name"], "args": c["function"].get("arguments") or "{}"} for c in m.get("tool_calls") or []]
            out.append({"role": "assistant", "text": text, "calls": calls})
        else:
            out.append({"role": "user", "text": text, "images": im})
    tools = [{"name": t["function"]["name"], "description": t["function"].get("description", ""), "parameters": t["function"].get("parameters") or {"type": "object", "properties": {}}}
             for t in q.get("tools") or [] if t.get("type") == "function"]
    return "\n\n".join(system), out, tools, {"max": q.get("max_tokens") or q.get("max_completion_tokens"), "stream": bool(q.get("stream"))}


def _lower_types(s):
    if isinstance(s, dict):
        return {k: (v.lower() if k == "type" and isinstance(v, str) else _lower_types(v)) for k, v in s.items()}
    return [_lower_types(x) for x in s] if isinstance(s, list) else s


def _said(v):
    """What a Gemini function response says, as text."""
    if isinstance(v, dict):
        for k in ("output", "result", "content", "error"):
            if isinstance(v.get(k), str):
                return v[k]
        return json.dumps(v, ensure_ascii=False)
    return v if isinstance(v, str) else json.dumps(v, ensure_ascii=False)


def from_gemini(q):
    si = q.get("systemInstruction") or q.get("system_instruction") or {}
    system = "\n".join(p.get("text", "") for p in si.get("parts", []))
    out, open_calls, n = [], [], 0
    for c in q.get("contents", []):
        ps = c.get("parts", [])
        text = "\n".join(p["text"] for p in ps if p.get("text") and not p.get("thought"))
        images = [(p["inlineData"].get("mimeType", "image/png"), p["inlineData"].get("data", "")) for p in ps if p.get("inlineData")]
        calls = [p["functionCall"] for p in ps if "functionCall" in p]
        results = [p["functionResponse"] for p in ps if "functionResponse" in p]
        if calls:
            made = []
            for f in calls:
                n += 1
                i = f.get("id") or f"call_{n}"
                open_calls.append((f["name"], i))
                made.append({"id": i, "name": f["name"], "args": json.dumps(f.get("args") or {})})
            out.append({"role": "assistant", "text": text, "calls": made})
        for f in results:
            i = f.get("id")
            if not i:
                i = next((x[1] for x in open_calls if x[0] == f.get("name")), "call_1")
                open_calls[:] = [x for x in open_calls if x[1] != i]
            out.append({"role": "tool", "text": _said(f.get("response")), "call_id": i})
        if (text or images) and not calls:
            out.append({"role": "assistant" if c.get("role") == "model" else "user", "text": text, "images": images, "calls": []})
    tools = [{"name": f["name"], "description": f.get("description", ""), "parameters": f.get("parametersJsonSchema") or _lower_types(f.get("parameters") or {"type": "object", "properties": {}})}
             for t in q.get("tools") or [] for f in t.get("functionDeclarations") or []]
    return system, out, tools, {"max": (q.get("generationConfig") or {}).get("maxOutputTokens"), "stream": True}


# ------------------------------------------------------------------ plain form -> the owner's API

def chat_body(model, system, messages, tools, opts):
    ms = [{"role": "system", "content": system}] if system else []
    for m in messages:
        if m["role"] == "assistant":
            o = {"role": "assistant", "content": m.get("text") or None}
            if m.get("calls"):
                o["tool_calls"] = [{"id": c["id"], "type": "function", "function": {"name": c["name"], "arguments": c["args"] or "{}"}} for c in m["calls"]]
            elif not o["content"]:
                continue
            ms.append(o)
        elif m["role"] == "tool":
            ms.append({"role": "tool", "tool_call_id": m["call_id"], "content": m.get("text") or "(no output)"})
        elif m.get("images"):
            ms.append({"role": "user", "content": [{"type": "text", "text": m.get("text") or "See the picture."}] +
                       [{"type": "image_url", "image_url": {"url": f"data:{a};base64,{b}"}} for a, b in m["images"]]})
        else:
            ms.append({"role": "user", "content": m.get("text") or ""})
    b = {"model": model, "messages": ms, "stream": True, "stream_options": {"include_usage": True}}
    if tools:
        b["tools"] = [{"type": "function", "function": {"name": t["name"], "description": t.get("description", ""), "parameters": t["parameters"]}} for t in tools]
    if opts.get("max"):
        b["max_tokens"] = opts["max"]
    if opts.get("effort") == "none":  # an answer without long thinking
        b.update({"thinking": {"type": "disabled"}} if "deepseek" in model.lower() else {"reasoning_effort": "low"})
    elif opts.get("effort"):
        b["reasoning_effort"] = opts["effort"]
        if opts["effort"] == "low" and "deepseek" in model.lower():
            b["thinking"] = {"type": "disabled"}
    return b


def messages_body(model, system, messages, tools, opts):
    ms = []

    def add(role, blocks):
        if ms and ms[-1]["role"] == role:
            ms[-1]["content"] += blocks
        else:
            ms.append({"role": role, "content": blocks})

    for m in messages:
        if m["role"] == "assistant":
            bl = [{"type": "text", "text": m["text"]}] if m.get("text") else []
            for c in m.get("calls") or []:
                try:
                    a = json.loads(c["args"] or "{}")
                except ValueError:
                    a = {}
                bl.append({"type": "tool_use", "id": c["id"], "name": c["name"], "input": a})
            if bl:
                add("assistant", bl)
        elif m["role"] == "tool":
            add("user", [{"type": "tool_result", "tool_use_id": m["call_id"], "content": m.get("text") or "(no output)", **({"is_error": True} if m.get("bad") else {})}])
        else:
            bl = [{"type": "image", "source": {"type": "base64", "media_type": a, "data": b}} for a, b in m.get("images") or []]
            add("user", bl + [{"type": "text", "text": m.get("text") or "."}])
    b = {"model": model, "messages": ms, "stream": True, "max_tokens": min(opts.get("max") or 32000, opts.get("most") or 1 << 30)}
    if system:
        # The start of the request is kept by Claude's prompt cache, so sending it again costs about a tenth.
        b["system"] = [{"type": "text", "text": system, "cache_control": {"type": "ephemeral"}}]
    if tools:
        b["tools"] = [{"name": t["name"], "description": t.get("description", ""), "input_schema": t["parameters"]} for t in tools]
    return b


_quirks = {}  # what each API refused once: never sent to it again
OPTIONAL = ("stream_options", "reasoning_effort", "thinking", "max_tokens")
_most = {}  # the longest answer a model can give, where its API has said so (the Claude format must name a number)
_blind = set()  # models whose API refused a picture


class NoWay(OSError):
    """The API could not be reached at all."""


_way = {}  # host: the address that worked last


def _dial(api, u, port):
    """
    Opens a line to the API. The addresses come from the phone itself (api["ips"]), and from Linux when those don't work, because
    Linux asks a name server of its own that some networks block. They are tried side by side, so one dead address costs no time.
    """
    host, why = u.hostname, []

    def race(addresses):
        got, over, lock = [], threading.Event(), threading.Lock()
        left = [len(addresses)]

        def one(a, wait):
            s = None
            if not over.wait(wait):
                try:
                    s = socket.create_connection((a, port), timeout=15)
                except OSError as e:
                    why.append(str(e))
            with lock:
                left[0] -= 1
                if s and not got:
                    got.append((a, s))
                    over.set()
                elif s:
                    s.close()
                if not left[0]:
                    over.set()
        for i, a in enumerate(addresses):
            threading.Thread(target=one, args=(a, 0.4 * i), daemon=True).start()
        over.wait(17)
        with lock:
            if not got:
                got.append(None)
            return got[0]

    def order(l):
        l = sorted(dict.fromkeys(l), key=lambda a: (a != _way.get(host), ":" in a))
        return l[:6]
    phone = order(api.get("ips") or [])
    hit = race(phone) if phone else None
    if not hit:
        try:
            own = order(x[4][0] for x in socket.getaddrinfo(host, port, type=socket.SOCK_STREAM))
        except OSError as e:
            own = []
            why.append(f"the address of {host} was not found: {e}")
        hit = race(own) if own else None
    if not hit:
        _way.pop(host, None)
        raise NoWay(why[-1] if why else "no answer")
    _way[host], sock = hit
    return sock


def _line_to(api, u, timeout):
    port = u.port or (443 if u.scheme == "https" else 80)
    sock = _dial(api, u, port)
    try:
        for level, name, v in ((socket.SOL_SOCKET, "SO_KEEPALIVE", 1), (socket.IPPROTO_TCP, "TCP_KEEPIDLE", 15), (socket.IPPROTO_TCP, "TCP_KEEPINTVL", 10),
                               (socket.IPPROTO_TCP, "TCP_KEEPCNT", 4), (socket.IPPROTO_TCP, "TCP_USER_TIMEOUT", 60000)):
            try:  # a phone changes between Wi-Fi and mobile data: a dead line is noticed after a minute, a thinking model is left alone
                sock.setsockopt(level, getattr(socket, name), v)
            except (OSError, AttributeError):
                pass
        if u.scheme == "https":
            sock = ssl.create_default_context().wrap_socket(sock, server_hostname=u.hostname)
            con = http.client.HTTPSConnection(u.hostname, port, timeout=timeout)
        else:
            con = http.client.HTTPConnection(u.hostname, port, timeout=timeout)
        sock.settimeout(timeout)
    except OSError as e:
        sock.close()
        raise NoWay(str(e))
    con.sock = con.line = sock
    con.over = threading.Event()
    return con


def _open(api, path, body, timeout, stopped):
    u = urllib.parse.urlsplit(api["base"].rstrip("/") + path)
    con = _line_to(api, u, timeout)

    def watch():  # Stop also ends a request that is still waiting for its first word
        while not con.over.wait(0.4):
            if stopped():
                try:
                    con.line.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                return
    threading.Thread(target=watch, daemon=True).start()
    h = {"Content-Type": "application/json", "Accept": "text/event-stream, application/json", "User-Agent": AGENT}
    if api.get("key"):
        h["Authorization"] = "Bearer " + api["key"]
        if api.get("format") == "Anthropic":
            h["x-api-key"] = api["key"]
    if api.get("format") == "Anthropic":
        h["anthropic-version"] = "2023-06-01"
    try:
        con.request("POST", u.path + (("?" + u.query) if u.query else ""), body=body, headers=h)
        return con, con.getresponse()
    except BaseException as e:
        con.over.set()
        con.close()
        if isinstance(e, http.client.HTTPException) and not isinstance(e, OSError):
            raise ConnectionError(f"it sent something that is no answer ({type(e).__name__})")
        raise


def _why(raw):
    try:
        j = json.loads(raw)
        e = j.get("error", j)
        return (e.get("message") or e.get("detail") or e.get("title") if isinstance(e, dict) else str(e)) or raw[:300]
    except (ValueError, AttributeError):
        t = re.search(r"<title>(.*?)</title>", raw, re.S | re.I)  # a gateway's error page
        return " ".join(t.group(1).split())[:300] if t else raw[:300]


# The server behind the API, or the gateway in front of it (Cloudflare: 520 to 530), had a fault of its own. The same request often works a moment later.
FAULT = {408, 425, 500, 502, 503, 504, *range(520, 531)}
FAULT_TRIES = 10
PASSING = re.compile(r"overloaded|rate.?limit|too many requests|temporar|try again|upstream|bad gateway|unavailable|timed? ?out|internal (server )?error|\b(429|50[0234]|52\d|530)\b", re.I)


def _fault_pause(tries):
    return min(2 ** (tries - 1), 15)


def ask(api, model, system, messages, tools, opts=None, on_wait=None, stopped=lambda: False):
    """
    Sends one request to the owner's API and yields what comes back, piece by piece:
    ("sent", bytes) ("text", s) ("think", s) ("call", index, id, name, args piece) ("usage", in, out, cached) ("stop", why)
    An API that is busy (429, 5xx) is asked again after a pause, so no harness ever sees it.
    """
    opts = dict(opts or {})
    anthropic = api.get("format") == "Anthropic"
    path = ("" if api["base"].rstrip("/").endswith("/v1") else "/v1") + "/messages" if anthropic else "/chat/completions"
    timeout = float(opts.get("timeout") or 900)
    tries = 0
    while True:
        if (api["base"], model) in _blind:
            messages = [{**m, "images": []} if m.get("images") else m for m in messages]
        opts["most"] = _most.get((api["base"], model))
        b = (messages_body if anthropic else chat_body)(model, system, messages, tools, opts)
        for k in _quirks.get(api["base"], ()):  # this API doesn't know that setting
            if k == "max_tokens" and "max_tokens" in b and not anthropic:
                b["max_completion_tokens"] = b.pop("max_tokens")
            else:
                b.pop(k, None)
        data = json.dumps(b, ensure_ascii=False).encode()
        try:
            con, r = _open(api, path, data, timeout, stopped)
        except OSError as e:
            tries += 1
            silent = isinstance(e, TimeoutError) and getattr(e, "errno", None) is None and not isinstance(e, NoWay)
            if tries > (1 if silent else 12) or stopped():
                raise ApiError(0, f"The API did not answer ({e})")
            if on_wait:
                on_wait(min(2 * tries, 10), "your API sent nothing, asking it again" if silent else f"no connection to your API ({str(e)[:90]}), trying again")
            _nap(min(2 * tries, 10), stopped)
            continue
        if r.status == 200:
            yield ("sent", len(data))
            late, held, said, broke = [], [], "", None
            try:
                if "event-stream" in (r.headers.get("Content-Type") or ""):
                    pieces = (_read_messages if anthropic else _read_chat)(_lines(r, stopped, late), lambda: late.append(con.line.settimeout(3)))
                else:
                    j = json.loads(r.read().decode("utf8", "replace"))
                    if j.get("error") and not j.get("choices"):
                        raise ApiError(200, _why(json.dumps(j)))
                    pieces = (_whole_messages if anthropic else _whole_chat)(j)
                for p in pieces:
                    if p[0] == "call":
                        held.append(p)  # a tool is used only when its request has come in whole
                        continue
                    if p[0] == "stop":
                        yield from held
                    elif p[0] == "text":
                        said += p[1]
                    yield p
                return
            except (OSError, http.client.HTTPException) as e:
                broke = e
            except ApiError as e:  # a fault that comes inside an answer
                if said or tries >= FAULT_TRIES - 1 or stopped() or not PASSING.search(e.says):
                    raise
                broke = e.says
            finally:
                con.over.set()
                con.close()
            tries += 1
            if tries > 12 or stopped():
                raise ApiError(0, f"The line to your API broke ({broke})")
            if on_wait:
                on_wait(min(2 * tries, 10), "the line to your API broke, going on")
            _nap(min(2 * tries, 10), stopped)
            if said.strip():
                messages = messages + [{"role": "assistant", "text": said, "calls": []}, {"role": "user", "text": "The connection broke here. Go on exactly where you stopped, without repeating anything."}]
            continue
        try:
            raw = r.read().decode("utf8", "replace")
        except (OSError, http.client.HTTPException) as e:
            raw = str(e)
        con.over.set()
        con.close()
        says = _why(raw)
        if r.status in (400, 422):
            if anthropic and "max_tokens" in says and _most.get((api["base"], model), 1 << 30) > 1024:
                now = b["max_tokens"]
                _most[(api["base"], model)] = max([int(x) for x in re.findall(r"\d{3,6}", says) if int(x) < now] or [now // 2])
                continue
            bad = next((k for k in OPTIONAL if k in b and (k in says or k in raw) and not (anthropic and k == "max_tokens")), None)
            if bad:
                _quirks.setdefault(api["base"], set()).add(bad)
                continue
        if r.status in (400, 404, 415, 422, 500) and any(m.get("images") for m in messages) and re.search(r"image|vision|multimodal|multi-modal", says + raw, re.I):
            _blind.add((api["base"], model))  # this model takes no pictures: it gets the words without them
            continue
        busy = r.status in (429, 529)
        if (busy or r.status in FAULT) and not stopped():
            tries += 1
            try:
                pause = float(r.headers.get("Retry-After") or 0)
            except ValueError:
                pause = 0
            pause = min(pause or (0.5 * min(tries, 12) if busy else _fault_pause(tries)), 60)
            if tries >= (40 if busy else FAULT_TRIES):
                raise ApiError(r.status, says if busy else f"The server of your API ({urllib.parse.urlsplit(api['base']).hostname}) has a fault. Arin asked it {tries} times. Wait a few minutes, or pick another model. It said: {says}")
            if on_wait:
                on_wait(pause, "the API is busy" if busy else f"your API's server has a fault ({r.status}), trying again, {tries} of {FAULT_TRIES}")
            _nap(pause, stopped)
            continue
        raise ApiError(r.status, says)


def _nap(seconds, stopped):
    end = time.time() + seconds
    while time.time() < end and not stopped():
        time.sleep(0.1)


def _lines(r, stopped, late=()):
    while True:
        try:
            raw = r.readline()
        except OSError:
            if late:  # everything had come already
                return
            raise
        if not raw:
            return
        if stopped():
            return
        line = raw.decode("utf8", "replace").strip()
        if line.startswith("data:"):
            d = line[5:].strip()
            if d == "[DONE]":
                return
            try:
                yield json.loads(d)
            except ValueError:
                continue


def _usage(u):
    cached = (u.get("prompt_tokens_details") or {}).get("cached_tokens") or u.get("prompt_cache_hit_tokens") or u.get("cache_read_input_tokens") or 0
    return u.get("prompt_tokens") or 0, u.get("completion_tokens") or 0, cached


def _read_chat(events, over=lambda: None):
    ids, stop = {}, "stop"
    for j in events:
        if j.get("error"):
            raise ApiError(200, _why(json.dumps(j)))
        if j.get("usage"):
            yield ("usage", *_usage(j["usage"]))
        for ch in j.get("choices") or []:
            d = ch.get("delta") or ch.get("message") or {}
            th = d.get("reasoning_content") or d.get("reasoning")
            if isinstance(th, str) and th:
                yield ("think", th)
            if d.get("content"):
                yield ("text", d["content"] if isinstance(d["content"], str) else _parts(d["content"])[0])
            for tc in d.get("tool_calls") or []:
                i, f = tc.get("index", 0), tc.get("function") or {}
                if i not in ids:
                    ids[i] = tc.get("id") or new_id("call_")
                a = f.get("arguments")
                yield ("call", i, ids[i], f.get("name") or "", a if isinstance(a, str) else json.dumps(a) if a else "")
            if ch.get("finish_reason"):
                stop = ch["finish_reason"]
                over()  # some APIs never close the line after the last word
    yield ("stop", stop)


def _whole_chat(j):
    if j.get("usage"):
        yield ("usage", *_usage(j["usage"]))
    ch = (j.get("choices") or [{}])[0]
    yield from _read_chat([{"choices": [{"message": {**(ch.get("message") or {}), "tool_calls": [{**t, "index": i} for i, t in enumerate((ch.get("message") or {}).get("tool_calls") or [])]},
                                         "finish_reason": ch.get("finish_reason") or "stop"}]}])


def _read_messages(events, over=lambda: None):
    blocks, tin, cached, tout, stop = {}, 0, 0, 0, "stop"
    for j in events:
        t = j.get("type")
        if t == "error":
            raise ApiError(200, _why(json.dumps(j)))
        if t == "message_start":
            u = (j.get("message") or {}).get("usage") or {}
            cached = u.get("cache_read_input_tokens") or 0
            tin = (u.get("input_tokens") or 0) + cached + (u.get("cache_creation_input_tokens") or 0)
        elif t == "content_block_start":
            b = j.get("content_block") or {}
            blocks[j["index"]] = b
            if b.get("type") == "tool_use":
                yield ("call", j["index"], b.get("id"), b.get("name"), "")
        elif t == "content_block_delta":
            d = j.get("delta") or {}
            if d.get("type") == "text_delta":
                yield ("text", d.get("text", ""))
            elif d.get("type") == "thinking_delta":
                yield ("think", d.get("thinking", ""))
            elif d.get("type") == "input_json_delta":
                b = blocks.get(j["index"], {})
                yield ("call", j["index"], b.get("id"), b.get("name"), d.get("partial_json", ""))
        elif t == "message_delta":
            tout = (j.get("usage") or {}).get("output_tokens") or tout
            stop = {"tool_use": "tool_calls", "max_tokens": "length"}.get((j.get("delta") or {}).get("stop_reason"), "stop")
            over()
        elif t == "message_stop":
            break
    yield ("usage", tin, tout, cached)
    yield ("stop", stop)


def _whole_messages(j):
    u = j.get("usage") or {}
    for i, b in enumerate(j.get("content") or []):
        if b.get("type") == "text":
            yield ("text", b.get("text", ""))
        elif b.get("type") == "tool_use":
            yield ("call", i, b.get("id"), b.get("name"), json.dumps(b.get("input") or {}))
    yield ("usage", u.get("input_tokens") or 0, u.get("output_tokens") or 0, u.get("cache_read_input_tokens") or 0)
    yield ("stop", {"tool_use": "tool_calls", "max_tokens": "length"}.get(j.get("stop_reason"), "stop"))


# ------------------------------------------------------------------ models that can't call tools

_INVOKE = re.compile(r'<(?:｜DSML｜)?invoke name="([\w.-]+)"\s*>(.*?)</(?:｜DSML｜)?invoke>', re.S)
_PARAM = re.compile(r'<(?:｜DSML｜)?parameter name="([\w.-]+)"([^>]*)>(.*?)</(?:｜DSML｜)?parameter>', re.S)
_SEP = re.compile(r"<｜tool▁call▁begin｜>(?:function<｜tool▁sep｜>)?([\w.-]+)(?:<｜tool▁sep｜>|\n)\s*(?:```json\s*)?(\{.*?\})\s*(?:```)?\s*<｜tool▁call▁end｜>", re.S)
_JSON = re.compile(r"<tool_call>\s*(\{.*?\})\s*</tool_call>", re.S)


def spilled(text, tools):
    """Some servers pass a tool call on as plain words, often among the thoughts, instead of as a call. This finds it at the end of the text. Returns [(name, args)]."""
    end = text.rstrip()[-24:]
    if not re.search(r"(invoke|calls?|calls_section|(call|calls)▁end｜)>$", end):
        return []
    have, out = {t["name"]: (t.get("parameters") or {}).get("properties") or {} for t in tools}, []
    for name, body in _INVOKE.findall(text[-60_000:]):
        a = {}
        for k, how, v in _PARAM.findall(body):
            kind = (have.get(name, {}).get(k) or {}).get("type", "string")
            if 'string="false"' in how or kind != "string" and 'string="true"' not in how:
                try:
                    v = json.loads(v)
                except ValueError:
                    pass
            a[k] = v
        out.append((name, a))
    for name, raw in _SEP.findall(text[-60_000:]) if not out else []:
        try:
            out.append((name, json.loads(raw)))
        except ValueError:
            pass
    for raw in _JSON.findall(text[-60_000:]) if not out else []:
        try:
            j = json.loads(raw)
            out.append((j.get("name"), j.get("arguments") or j.get("parameters") or {}))
        except ValueError:
            pass
    return [(n, json.dumps(a, ensure_ascii=False)) for n, a in out if n in have]


BLOCK = re.compile(r"```arin\s*\n(.*?)\n?```", re.S)


def _as_text(system, messages, tools):
    """The tools and their results written out as plain text."""
    rows = "\n".join(f"- {t['name']}: {t.get('description', '')} Inputs: {json.dumps(t['parameters'].get('properties', {}), ensure_ascii=False)}" for t in tools)
    system += ("\n\nTOOLS. To use one, write exactly one block and then stop:\n```arin\n{\"tool\": \"name\", \"input\": {...}}\n```\nThe result comes in the next message. "
               "Without a block, your text is your final answer.\n" + rows)
    out = []
    for m in messages:
        if m["role"] == "assistant":
            blocks = "".join("\n```arin\n" + json.dumps({"tool": c["name"], "input": json.loads(c["args"] or "{}")}, ensure_ascii=False) + "\n```" for c in m.get("calls") or [])
            out.append({"role": "assistant", "text": (m.get("text") or "") + blocks})
        elif m["role"] == "tool":
            out.append({"role": "user", "text": "RESULT:\n" + (m.get("text") or "(no output)")})
        else:
            out.append(m)
    return system, out


def ask_any(api, model, system, messages, tools, opts=None, on_wait=None, stopped=lambda: False):
    """Like ask(), and also for models that can't call tools: those get them as text."""
    if tools and "tools" not in _quirks.get(api["base"] + model, ()):
        try:
            yield from ask(api, model, system, messages, tools, opts, on_wait, stopped)
            return
        except ApiError as e:
            if not (e.code in (400, 404, 422, 501) and re.search(r"tool|function", e.says, re.I)):
                raise
            _quirks.setdefault(api["base"] + model, set()).add("tools")
    if not tools:
        yield from ask(api, model, system, messages, tools, opts, on_wait, stopped)
        return
    system, messages = _as_text(system, messages, tools)
    text = ""
    for p in ask(api, model, system, messages, [], opts, on_wait, stopped):
        if p[0] == "text":
            text += p[1]
        elif p[0] != "stop":
            yield p
    found = BLOCK.search(text)
    said = text[:found.start()].strip() if found else text
    if said:
        yield ("text", said)
    if found:
        try:
            j = json.loads(found[1])
            yield ("call", 0, new_id("call_"), j.get("tool", ""), json.dumps(j.get("input") or {}))
        except ValueError:
            yield ("call", 0, new_id("call_"), tools[0]["name"], '{"cmd": "echo The block was not valid JSON, write it again; false"}')
    yield ("stop", "tool_calls" if found else "stop")


def models(api, timeout=30):
    """The API's own model list."""
    base = api["base"].rstrip("/")
    path = base + ("/models" if api.get("format") != "Anthropic" or base.endswith("/v1") else "/v1/models")
    u = urllib.parse.urlsplit(path)
    con = _line_to(api, u, timeout)
    con.request("GET", u.path, headers={"Authorization": "Bearer " + api.get("key", ""), "x-api-key": api.get("key", ""), "anthropic-version": "2023-06-01", "User-Agent": AGENT})
    r = con.getresponse()
    raw = r.read().decode("utf8", "replace")
    con.over.set()
    con.close()
    if r.status != 200:
        raise ApiError(r.status, _why(raw))
    j = json.loads(raw)
    rows = j.get("data") or j.get("models") or [] if isinstance(j, dict) else j
    return [m.get("id") or m.get("name") if isinstance(m, dict) else str(m) for m in rows]


# ------------------------------------------------------------------ the answer, in the harness's own format

class Writer:
    """Collects one answer and writes it to the harness, live where the harness can read it live."""
    kind = ""

    def __init__(self, h, model, stream, customs=()):
        self.h, self.model, self.stream, self.customs = h, model, stream, set(customs)
        self.said, self.calls, self.open, self.usage = "", [], False, (0, 0, 0)

    def begin(self):
        if self.open:
            return
        self.open = True
        if self.stream:
            self.h.send_response(200)
            self.h.send_header("Content-Type", "text/event-stream")
            self.h.send_header("Cache-Control", "no-cache")
            self.h.send_header("Connection", "close")
            self.h.end_headers()
            self.h.close_connection = True
            self.head()

    def ev(self, data, name=None):
        self.h.wfile.write((f"event: {name}\n" if name else "").encode() + b"data: " + json.dumps(data, ensure_ascii=False).encode() + b"\n\n")
        self.h.wfile.flush()

    def ping(self):
        """Keeps the line open while the owner decides or the API is busy."""
        self.begin()
        if self.stream:
            self.h.wfile.write(b": still here\n\n")
            self.h.wfile.flush()

    def whole(self, data):
        raw = json.dumps(data, ensure_ascii=False).encode()
        self.h.send_response(200)
        self.h.send_header("Content-Type", "application/json")
        self.h.send_header("Content-Length", str(len(raw)))
        self.h.end_headers()
        self.h.wfile.write(raw)

    def text(self, s):
        if not s:
            return
        self.begin()
        self.said += s
        if self.stream:
            self.piece(s)

    def call(self, i, name, args):
        self.begin()
        self.calls.append((i, name, args))
        if self.stream:
            self.tool(len(self.calls) - 1, i, name, args)

    def end(self, usage=(0, 0, 0)):
        self.begin()
        self.usage = usage
        self.finish() if self.stream else self.whole(self.all())

    def fail(self, code, says):
        raw = json.dumps({"type": "error", "error": {"type": "api_error", "message": says, "code": code}}).encode()
        try:
            if self.open and self.stream:
                self.text(f"\n[{says}]")
                self.end()
                return
            self.h.send_response(code if 400 <= code < 600 else 502)
            self.h.send_header("Content-Type", "application/json")
            self.h.send_header("Content-Length", str(len(raw)))
            self.h.end_headers()
            self.h.wfile.write(raw)
        except OSError:
            pass

    def head(self): pass
    def piece(self, s): pass
    def tool(self, n, i, name, args): pass
    def finish(self): pass
    def all(self): return {}


class ToAnthropic(Writer):
    def head(self):
        self.id, self.at, self.live = new_id("msg_"), -1, None
        self.ev({"type": "message_start", "message": {"id": self.id, "type": "message", "role": "assistant", "model": self.model, "content": [], "stop_reason": None,
                 "stop_sequence": None, "usage": {"input_tokens": 1, "output_tokens": 1}}}, "message_start")

    def _start(self, kind, block):
        self._close()
        self.at += 1
        self.live = kind
        self.ev({"type": "content_block_start", "index": self.at, "content_block": block}, "content_block_start")

    def _close(self):
        if self.live:
            self.ev({"type": "content_block_stop", "index": self.at}, "content_block_stop")
            self.live = None

    def ping(self):
        self.begin()
        if self.stream:
            self.ev({"type": "ping"}, "ping")

    def piece(self, s):
        if self.live != "text":
            self._start("text", {"type": "text", "text": ""})
        self.ev({"type": "content_block_delta", "index": self.at, "delta": {"type": "text_delta", "text": s}}, "content_block_delta")

    def tool(self, n, i, name, args):
        self._start("tool", {"type": "tool_use", "id": i, "name": name, "input": {}})
        self.ev({"type": "content_block_delta", "index": self.at, "delta": {"type": "input_json_delta", "partial_json": args}}, "content_block_delta")

    def finish(self):
        self._close()
        self.ev({"type": "message_delta", "delta": {"stop_reason": "tool_use" if self.calls else "end_turn", "stop_sequence": None},
                 "usage": {"input_tokens": self.usage[0], "output_tokens": self.usage[1]}}, "message_delta")
        self.ev({"type": "message_stop"}, "message_stop")

    def all(self):
        c = ([{"type": "text", "text": self.said}] if self.said else []) + [{"type": "tool_use", "id": i, "name": n, "input": json.loads(a or "{}")} for i, n, a in self.calls]
        return {"id": new_id("msg_"), "type": "message", "role": "assistant", "model": self.model, "content": c, "stop_reason": "tool_use" if self.calls else "end_turn",
                "stop_sequence": None, "usage": {"input_tokens": self.usage[0], "output_tokens": self.usage[1]}}


class ToResponses(Writer):
    def _base(self, status):
        return {"id": self.id, "object": "response", "created_at": int(time.time()), "model": self.model, "status": status, "output": []}

    def head(self):
        self.id, self.items, self.msg = new_id("resp_"), [], None
        self.ev({"type": "response.created", "response": self._base("in_progress")}, "response.created")

    def piece(self, s):
        if self.msg is None:
            self.msg = {"type": "message", "id": new_id("msg_"), "status": "in_progress", "role": "assistant", "content": []}
            self.ev({"type": "response.output_item.added", "output_index": len(self.items), "item": self.msg}, "response.output_item.added")
            self.at = len(self.items)
            self.items.append(self.msg)
        self.ev({"type": "response.output_text.delta", "item_id": self.msg["id"], "output_index": self.at, "content_index": 0, "delta": s}, "response.output_text.delta")

    def _done_text(self):
        if self.msg and self.msg["status"] != "completed":
            self.msg.update(status="completed", content=[{"type": "output_text", "text": self.said, "annotations": []}])
            self.ev({"type": "response.output_item.done", "output_index": self.at, "item": self.msg}, "response.output_item.done")

    def _item(self, i, name, args):
        if name in self.customs:
            return {"type": "custom_tool_call", "id": new_id("ctc_"), "status": "completed", "call_id": i, "name": name, "input": json.loads(args or "{}").get("input", "")}
        return {"type": "function_call", "id": new_id("fc_"), "status": "completed", "call_id": i, "name": name, "arguments": args or "{}"}

    def tool(self, n, i, name, args):
        self._done_text()
        o = self._item(i, name, args)
        self.items.append(o)
        self.ev({"type": "response.output_item.added", "output_index": len(self.items) - 1, "item": o}, "response.output_item.added")
        self.ev({"type": "response.output_item.done", "output_index": len(self.items) - 1, "item": o}, "response.output_item.done")

    def _use(self):
        return {"input_tokens": self.usage[0], "output_tokens": self.usage[1], "total_tokens": self.usage[0] + self.usage[1],
                "input_tokens_details": {"cached_tokens": self.usage[2]}, "output_tokens_details": {"reasoning_tokens": 0}}

    def finish(self):
        self._done_text()
        self.ev({"type": "response.completed", "response": {**self._base("completed"), "output": self.items, "usage": self._use()}}, "response.completed")

    def all(self):
        self.id = new_id("resp_")
        out = [{"type": "message", "id": new_id("msg_"), "status": "completed", "role": "assistant", "content": [{"type": "output_text", "text": self.said, "annotations": []}]}] if self.said else []
        return {**self._base("completed"), "output": out + [self._item(*c) for c in self.calls], "usage": self._use()}


class ToChat(Writer):
    def head(self):
        self.id = new_id("chatcmpl-")
        self._chunk({"role": "assistant", "content": ""})

    def _chunk(self, delta, stop=None, usage=None):
        o = {"id": self.id, "object": "chat.completion.chunk", "created": int(time.time()), "model": self.model, "choices": [{"index": 0, "delta": delta, "finish_reason": stop}]}
        if usage:
            o["usage"] = usage
        self.ev(o)

    def _use(self):
        return {"prompt_tokens": self.usage[0], "completion_tokens": self.usage[1], "total_tokens": self.usage[0] + self.usage[1]}

    def piece(self, s):
        self._chunk({"content": s})

    def tool(self, n, i, name, args):
        self._chunk({"tool_calls": [{"index": n, "id": i, "type": "function", "function": {"name": name, "arguments": args}}]})

    def finish(self):
        self._chunk({}, "tool_calls" if self.calls else "stop", self._use())
        self.h.wfile.write(b"data: [DONE]\n\n")
        self.h.wfile.flush()

    def all(self):
        m = {"role": "assistant", "content": self.said or None}
        if self.calls:
            m["tool_calls"] = [{"id": i, "type": "function", "function": {"name": n, "arguments": a}} for i, n, a in self.calls]
        return {"id": new_id("chatcmpl-"), "object": "chat.completion", "created": int(time.time()), "model": self.model,
                "choices": [{"index": 0, "message": m, "finish_reason": "tool_calls" if self.calls else "stop"}], "usage": self._use()}


class ToGemini(Writer):
    def _one(self, parts, end=False):
        o = {"candidates": [{"index": 0, "content": {"role": "model", "parts": parts}}], "modelVersion": self.model, "responseId": self.id}
        if end:
            o["candidates"][0]["finishReason"] = "STOP"
            o["usageMetadata"] = {"promptTokenCount": self.usage[0], "candidatesTokenCount": self.usage[1], "totalTokenCount": self.usage[0] + self.usage[1]}
        return o

    def head(self):
        self.id = new_id("")

    def ping(self):
        self.begin()  # Google's reader takes only data lines, so nothing extra is sent

    def piece(self, s):
        self.ev(self._one([{"text": s}]))

    def tool(self, n, i, name, args):
        self.ev(self._one([{"functionCall": {"id": i, "name": name, "args": json.loads(args or "{}")}}]))

    def finish(self):
        self.ev(self._one([{"text": ""}], True))

    def all(self):
        self.id = new_id("")
        return self._one(([{"text": self.said}] if self.said else []) + [{"functionCall": {"id": i, "name": n, "args": json.loads(a or "{}")}} for i, n, a in self.calls], True)


FORMATS = {"anthropic": (from_anthropic, ToAnthropic), "responses": (from_responses, ToResponses), "chat": (from_chat, ToChat), "gemini": (from_gemini, ToGemini)}


def format_of(path):
    """Which format a harness speaks, from the address it calls."""
    p = path.split("?")[0]
    if p.endswith("/messages"):
        return "anthropic"
    if p.endswith("/responses"):
        return "responses"
    if p.endswith("/chat/completions"):
        return "chat"
    if "enerateContent" in p:
        return "gemini"
    return None
