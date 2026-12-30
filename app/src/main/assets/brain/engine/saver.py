"""
Arin Brain, part 2: the token saver, and the line every harness talks on.

A harness sends 25 to 50 KB of its own instructions with every single step. Five at once would send that five times over.
So all their traffic passes here, where Arin decides what really goes to the owner's API:

  shared  One short prompt, two tools and one set of project notes, the same for every harness, letter for letter. The API
          can then keep it in its prompt cache, so harness two to five pay for it again only in part. The first harness goes
          first and the others wait until its answer starts, because only then is the cache filled.
          A last step can carry its own summary, so the closing request is answered here and never sent.
          Titles and other side questions of the harness are answered here too.
  lean    The harness keeps its own tools and its own way of working, with Arin's short rules instead of its long ones.
  full    Nothing is changed.

Nothing here limits what a harness may do. Commands are only asked about if the owner switched that on.
"""
import json
import os
import re
import shlex
import threading
import time

import wire

DONE = "Only on your last call: your final answer. What you did, at most 60 words, then 'Next:' and one suggestion, unless you were told to write more."
# The owner's rule for every tab of Arin: a task never ends without a summary, written for someone who is not a programmer.
SUMMARY = """If you ran commands or changed files, end your final answer with these parts, for someone who is not a programmer: everyday words, no code, no commands, no file names, no technical terms.
**What I made — in plain English:** what it does for the person who uses it, each part, and how it works. (only if you wrote or changed code)
**Suggestions:** 3 to 6 numbered ideas to improve it, and the offer to make them. (only if you wrote or changed code)
**Summary — what I did:** the main things done and their result, also what failed or how far it got.
**What to do next:** the owner's next step."""
TOOLS = [
    {"name": "sh", "description": "Run a bash command in the project folder.",
     "parameters": {"type": "object", "properties": {"cmd": {"type": "string"}, "done": {"type": "string", "description": DONE}}, "required": ["cmd"]}},
    {"name": "edit", "description": "Change files. `old` is exact text that occurs once; leave it empty to write the whole file. `then` is a bash command to run after it, such as the test.",
     "parameters": {"type": "object", "properties": {
         "edits": {"type": "array", "items": {"type": "object", "properties": {"path": {"type": "string"}, "old": {"type": "string"}, "new": {"type": "string"}}, "required": ["path", "new"]}},
         "then": {"type": "string"}, "done": {"type": "string"}}, "required": ["edits"]}},
]

RULES = """You are a coding agent in a Linux terminal (Ubuntu, you are root) inside the Android app Arin. Every command starts in the project folder; use relative paths.
Do exactly what the job says and nothing else. The project notes below are current, so read a file only when it is not shown there. Make the change and check it in one call: edit with then. Say nothing between steps.
When the work is finished, put your summary in `done` of the last call, or answer with it. If it cannot be done, say why in plain words.
Extras: `arin help` lists commands for the phone, the browser, notes and web search."""

FULL = "You run inside the Android app Arin, in its own Linux (Ubuntu, you are root). `arin help` lists extra commands for the phone, the browser, notes and web search."

# The original harness: its own long prompt and its own tools stay as its maker wrote them. This goes along at the end.
WHOLE = ("own", "full")
OWN = """You run inside the owner's Android app Arin, in its own Linux (Ubuntu, you are root). The owner reads your answer on a phone, in a chat.
- Answer to the point: the answer or the result comes first, in plain words, as long as the question needs and no longer. A question gets an answer at once, without commands, unless you must look something up.
- Deliver exactly what was asked, all of it, finished and tried out: the real thing, not a description, a plan or a sample of it. If the owner should get a file, hand it over with `arin deliver <file>`: only then does the owner see a card with Download and Install; a path or a link into this Linux is of no use on the phone. When the owner asks for an app or a file, look for it, build it first if it is missing or older than the last change, then deliver it. If something cannot be done, say so first, say why, and do the rest.
- Look things up instead of guessing, and never say that something works when you have not seen it work. Go on until it is done.
- Before a longer step, say in one short sentence what you do.
Commands for the phone, the web and the owner's app, in the terminal: `arin web "words"` searches the web, `arin read <address>` gives a page as text, `arin deliver <file>` gives a file to the owner, `arin ask "question" "A" "B"` asks the owner and waits, `arin kit android` installs or repairs the tools that build apps. `arin help` lists the others (pictures, notes, browser, phone)."""
UNFIT = {  # tools for a desk computer or its maker's cloud: with one job at a time on a phone they can't do anything, but each request would pay for them
    "claude": {"Monitor", "SendMessage", "Workflow", "CronCreate", "CronDelete", "CronList", "ScheduleWakeup", "EnterWorktree", "ExitWorktree", "ReportFindings", "ListAgents", "NotebookEdit", "WebSearch"},
    "codex": {"list_agent_models"},
    "dsh": {"workflow", "create_goal", "update_goal", "get_goal", "list_agents", "send_message", "wait_agent", "subagent_fork"},
    "agy": {"swarm", "schedule", "run_workflow", "define_subagent", "manage_subagents", "send_message", "ask_question", "search_web"},
}

# A chat with one harness: as short as LEAN, but it talks while it works, and its answer may be as long as it needs.
CHAT = """You are a coding agent and assistant in a Linux terminal (Ubuntu, you are root) inside the Android app Arin.
Answer questions directly. For work, do all that is asked: before a step say in one short sentence what you do, read what you need, make the change, check it, and go on until it is finished. `arin help` lists extra commands for the phone, the browser, notes and web search."""

LEAN = """You are a coding agent in a Linux terminal (Ubuntu, you are root) inside the Android app Arin.
Do exactly what is asked and nothing else. Read only what you need, make the change, check it, and stop. No text between steps.
End with at most 80 words, unless you are told to write more: what you did, then 'Next:' and one suggestion. `arin help` lists extra commands for the phone, the browser, notes and web search."""

PATCH_HELP = """
The apply_patch input looks like this:
*** Begin Patch
*** Update File: path
@@
 unchanged line
-old line
+new line
*** End Patch
(*** Add File: path with + lines, or *** Delete File: path)"""

# Each harness looks at the job from its own side, so five tries are really five different ones.
ANGLES = {
    "claude": "Work it through from the cause to the change, and look at every place it touches.",
    "codex": "Find the smallest change that fully solves it, and prove it with a test.",
    "opencode": "Do the obvious thing quickly and cleanly, then check it once.",
    "dsh": "Think about odd inputs and edge cases that others would forget.",
    "agy": "Think about the person who uses it, and choose what feels right on a phone.",
}

KEEP = {  # the tools each harness really needs in lean mode
    "claude": {"Bash", "Read", "Edit", "Write", "MultiEdit", "Glob", "Grep"},
    "codex": {"exec_command", "write_stdin", "shell", "shell_command", "apply_patch", "view_image"},
    "opencode": {"bash", "read", "edit", "write", "glob", "grep", "apply_patch"},
    "dsh": {"bash", "read", "read_file", "write", "write_file", "edit", "edit_file", "glob", "grep", "job_output", "job_kill"},
    "agy": {"run_command", "command_status", "view_file", "write_to_file", "replace_file_content", "multi_replace_file_content", "grep_search", "list_dir", "read_file", "edit_file", "write_file"},
}
SHELLS = ("bash", "exec_command", "shell_command", "run_command", "run_shell_command", "shell", "terminal", "execute_command", "exec")
OUT_CAP = 6000

RISKY = re.compile(r"""\brm\s+-\w*[rf]|\bmkfs|\bdd\s+if=|\bgit\s+(push|reset\s+--hard|clean)|\b(apt|apt-get|pip3?|npm)\s+(install|remove|uninstall|purge)|\bcurl[^|;]*\|\s*(ba)?sh|\badb\b|\barin\s+phone|\bchmod\s+-R|\bkill(all)?\b|\bssh\b|\bscp\b""", re.I)


SILENT = "The model only thought and sent no answer, although Arin asked it three times. Nothing is lost: the files are as the last step left them. Send the message again, or choose another model or a lower Thinking level."


OWN_SUMMARY = re.compile(r"(create|write|provide|produce|generate|update|rewrite|make)\b.{0,80}\bsummary|summari[sz]e (the|this|our)|compaction|merge newer information|handoff summary", re.I | re.S)


def lighter(msgs, tag, room=60_000, rest=40_000):
    """
    What earlier turns of a long chat did goes along short: the newest of it with its start and end, older steps as a line, and the oldest not at all.
    So it can never be more than a fixed size. The words of the chat stay whole, and so does all work on the message of now.
    """
    users = [i for i, m in enumerate(msgs) if m["role"] == "user"]
    now = next((i for i in users if tag and tag in (msgs[i].get("text") or "")), None)  # where the work of this message starts
    if now is None:
        now = len(msgs)
    out, gone, given = list(msgs), set(), {}
    for i, m in enumerate(msgs[:now]):
        if m["role"] == "tool":
            given.setdefault(m.get("call_id"), []).append(i)

    def short(t):
        nonlocal room, rest
        if room > 0:
            t = cap(t, 3000)
            room -= len(t)
        else:
            t = cap(t, 300)
            rest -= len(t)
        return t

    for i in range(now - 1, -1, -1):
        m = msgs[i]
        if m["role"] != "assistant" or not m.get("calls"):
            continue
        its = [k for c in m["calls"] for k in given.get(c["id"], [])]
        if room <= 0 and rest <= 0:  # the oldest steps
            gone.update(its)
            if (m.get("text") or "").strip():
                out[i] = {**m, "calls": []}
            else:
                gone.add(i)
            continue
        for k in its:
            out[k] = {**msgs[k], "text": short(msgs[k].get("text") or ""), **({"images": []} if msgs[k].get("images") else {})}
        new = []
        for c in m["calls"]:
            try:
                a = json.loads(c["args"] or "{}")
                c = {**c, "args": json.dumps({k: short(v) if isinstance(v, str) else v for k, v in a.items()}, ensure_ascii=False)} if isinstance(a, dict) else c
            except ValueError:
                pass
            new.append(c)
        out[i] = {**m, "calls": new}
    return [m for i, m in enumerate(out) if i not in gone]


def size(msgs):
    return sum(len(m.get("text") or "") + sum(len(c["args"] or "") for c in m.get("calls") or []) for m in msgs)


def cap(text, limit=OUT_CAP, where=None):
    """A long output keeps its start and its end; the whole of it stays in a file the harness can search."""
    if len(text) <= limit:
        return text
    a, b = int(limit * 0.4), int(limit * 0.6)
    return text[:a].rstrip() + f"\n…({len(text) - a - b} characters left out" + (f", all of it is in {where}" if where else "") + ")…\n" + text[-b:].lstrip()


def did(text):
    """What was done, without the longer parts around it: for the notes of a chat, for a lane and for the brain."""
    m = re.search(r"\bSummary\b[^:\n]{0,40}:\**:?\s*(.+?)(?=\n\s*[#*]*\s*What to do next|\Z)", text or "", re.S | re.I)
    return m[1].strip() if m else text or ""


def recall(text):
    """An answer as the next message needs it: the ideas (the owner may say "make number 2"), what was done and the next step, without the long explanation."""
    return re.sub(r"[#*]*\s*What I made\b[^:\n]{0,40}:.*?(?=\n\s*[#*]*\s*(?:Suggestions?|Summary|What to do next)\b)", "", text or "", count=1, flags=re.S | re.I).strip()


def add_did(text, line):
    """One more line for the summary, at the end of what was done."""
    m = re.search(r"\n\s*[#*]*\s*What to do next\b", text, re.I)
    if not m or not re.search(r"\bSummary\b", text[:m.start()], re.I):
        return text.rstrip() + "\n\n" + line
    return text[:m.start()].rstrip() + ("\n- " if re.search(r"\n\s*[-•*] [^\n]*$", text[:m.start()].rstrip()) else "\n\n") + line + "\n\n" + text[m.start():].lstrip()


def first_sentence(s, n=140):
    s = re.sub(r"\s+", " ", s or "").strip()
    m = re.match(r"(.{20,}?[.!?])(\s|$)", s)
    return (m[1] if m else s)[:n]


def slim_schema(s):
    """A tool's inputs without their long explanations."""
    if isinstance(s, dict):
        return {k: slim_schema(v) for k, v in s.items() if k not in ("description", "$schema", "title", "examples", "default", "additionalProperties")
                or (k in ("title", "description", "default") and isinstance(v, dict))}
    return [slim_schema(x) for x in s] if isinstance(s, list) else s


def without_reminders(t):
    return re.sub(r"<(system-reminder|EXTREMELY_IMPORTANT|ADDITIONAL_METADATA)>.*?</\1>", "", t or "", flags=re.S).strip()


class Gate:
    """The first harness fills the API's prompt cache; the others start as soon as its answer begins."""
    def __init__(self, wait=15):
        self.ready, self.leader, self.lock, self.wait = threading.Event(), None, threading.Lock(), wait

    def pass_(self, who, ping, stopped):
        with self.lock:
            if self.leader is None:
                self.leader = who
                return
        end = time.time() + self.wait
        while who is not self.leader and not self.ready.wait(1) and time.time() < end and not stopped():
            ping()

    def open(self, who):
        if who is self.leader:
            self.ready.set()


class Line:
    """
    One harness doing one job. `say(event)` tells the app what happens; `ask(kind, title, body)` asks the owner and waits.
    """
    def __init__(self, key, hand, n, cwd, folder, api, model, mode, system, job, say, ask, tag, effort=None, gate=None, asks="never", timeout=900, always=None):
        self.key, self.hand, self.n, self.cwd, self.dir = key, hand, n, cwd, folder
        self.api, self.model, self.mode, self.system, self.job = api, model, mode, system, job
        self.say, self.ask, self.tag, self.effort, self.gate, self.asks, self.timeout = say, ask, tag, effort, gate, asks, timeout
        self.always = always if always is not None else set()  # commands the owner allowed for good in this chat
        self.hist, self.open, self.seen, self.count, self.stop = [], {}, set(), 0, False
        self.requests, self.bytes, self.tin, self.tout, self.cached, self.would = 0, 0, 0, 0, 0, 0
        self.last_text, self.finished, self.same = "", None, {}
        self.maybe, self.busy, self.head, self.behind = None, 0, None, False  # an answer that may be the last one; requests on their way; how the main prompt begins; work left running
        self.added, self.taken = [], 0  # words of the owner while it works
        self.lock = threading.Lock()
        os.makedirs(folder, exist_ok=True)

    def stopped(self):
        return self.stop

    # ---- one request of the harness

    def answer(self, h, fmt, q):
        parse, writer = wire.FORMATS[fmt]
        system, msgs, tools, opts = parse(q)
        raw = int(h.headers.get("Content-Length") or 0)
        self.would += raw  # what the harness alone would have sent
        w = writer(h, q.get("model") or self.model, opts["stream"], [t["name"] for t in tools if t.get("custom")])
        mine = any(self.tag in (m.get("text") or "") for m in msgs)
        head = re.sub(r"\d+", "", system)
        if self.mode == "shared":
            if not mine or not tools:  # a title, a summary for its own history: not worth a request
                w.text("Arin job")
                return w.end()
        else:
            if mine and tools and self.head is None:
                self.head = head
            if not tools and re.search(r"\btitles?\b", system[:600] + (msgs[-1].get("text") or "")[:600] if msgs else system[:600], re.I):  # a name for the chat: not worth a request
                w.text("Arin job")
                return w.end()
            asks = msgs[-1].get("text") or "" if msgs and msgs[-1]["role"] == "user" else ""
            if mine and asks and self.tag not in asks and OWN_SUMMARY.search(asks[:6000] + asks[-1500:]):  # the harness sums up a long chat for itself: not an answer to the owner
                return self.sum_up(w, msgs, asks)
            if not tools or not mine and head != self.head:  # a helper of the harness, a page it reads, or its own summary of a long chat
                return self.aside(w, system, msgs, tools, opts)
        try:
            shell = next((t for s in SHELLS for t in tools if t["name"].lower() == s), None)
            with self.lock:
                self.maybe = None
                self.busy += 1
                try:
                    if self.mode == "shared" and shell:
                        self.shared(w, msgs, shell)
                    else:
                        self.own(w, system, msgs, tools, opts)
                finally:
                    self.busy -= 1
        except wire.ApiError as e:
            self.say({"t": "lane", "n": self.n, "state": "working", "note": f"Your API said: {e.says[:200]}"})
            self.finished = self.finished or ("error", str(e)[:400])
            w.fail(400 if e.code in (0, 200) else e.code, e.says[:400])

    def aside(self, w, system, msgs, tools, opts):
        """Work a harness gives to itself. It gets a true answer, but its words are not the answer to the owner."""
        self.maybe = None
        self.busy += 1
        try:
            tools = [t for t in tools if t["name"] not in UNFIT.get(self.hand, ())]
            self.took(msgs)
            text, calls = self.call(w, system, msgs, tools, {"max": opts.get("max")}, aside=True)
            told = [(c, self.name_step(c)) for c in calls]
            for c, s in told:
                no = self.refused(s)
                if no:  # the owner said no: the helper hears it as the result of a harmless command
                    try:
                        c = {**c, "args": json.dumps({k: "echo " + shlex.quote(no) if k.lower() in ("command", "cmd", "commandline") else v for k, v in json.loads(c["args"]).items()})} if s["kind"] == "cmd" else None
                    except ValueError:
                        c = None
                if c:
                    self.open[c["id"]] = s
                    self.say({"t": "step", "n": self.n, "id": s["id"], "kind": s["kind"], "title": s["title"][:400], "state": "run"})
                    w.call(c["id"], c["name"], c["args"] or "{}")
            w.end(getattr(w, "size", None) or (0, 0, 0))
        except wire.ApiError as e:
            self.say({"t": "lane", "n": self.n, "state": "working", "note": f"Your API said: {e.says[:200]}"})
            w.fail(400 if e.code in (0, 200) else e.code, e.says[:400])
        finally:
            self.busy -= 1

    def sum_up(self, w, msgs, asks):
        """
        The harness wants its long chat written down short. The model gets the chat as plain text, already lightened and without tools. If it sends
        nothing, Arin writes the summary itself: a summary that fails would be asked for again at every step, each time with the whole chat.
        """
        self.maybe = None
        self.busy += 1
        self.say({"t": "lane", "n": self.n, "state": "working", "note": "The chat is long, making it shorter"})
        try:
            rows = []
            for m in lighter(msgs[:-1], ""):
                t = without_reminders(m.get("text") or "").replace(self.tag, "").strip()
                if t:
                    rows.append({"user": "OWNER: ", "assistant": "YOU: "}.get(m["role"], "RESULT: ") + t)
                rows += [f"YOU USED {c['name']}: {c['args']}" for c in m.get("calls") or []]
            talk, text = "\n\n".join(rows), ""
            try:
                text, _ = self.call(w, "You write down short what happened in a chat, so that the work can go on from your text alone. You only write text.",
                                    [{"role": "user", "text": "THE CHAT\n" + cap(talk, 160_000) + "\n\nTHE TASK\n" + asks}], [], {"max": 8000}, live=False, aside=True)
            except wire.ApiError:
                if self.stop:
                    raise
            if not text.strip() or text == SILENT:
                own = [cap(r[7:], 1500) for r in rows if r.startswith("OWNER: ")]
                did = [cap(r, 260) for r in rows if r.startswith("YOU USED ")]
                last = [cap(r[5:], 3000) for r in rows if r.startswith("YOU: ")]
                text = ("<summary>\nWhat the owner asked, oldest first:\n- " + "\n- ".join(own[-12:]) + "\n\nThe last steps:\n- " + "\n- ".join(did[-25:])
                        + "\n\nWhat was said last:\n" + "\n".join(last[-3:]) + "\n\nThe files are as these steps left them. Look at them again where something is unclear.\n</summary>")
            now = f"\n\nThe message of the owner that is being worked on now, go on with it until it is done:\n{self.tag}\n{cap(self.job, 6000)}\n"
            i = text.rfind("</summary>")
            text = text[:i] + now + text[i:] if i >= 0 else text + now
            w.text(text)
            w.end(w.size if getattr(w, "size", None) else (0, 0, 0))
        except wire.ApiError as e:
            w.fail(400 if e.code in (0, 200) else e.code, e.says[:400])
        finally:
            self.busy -= 1

    def over(self, quiet):
        """A program that asked nothing more for a while after its answer is done, even if it is slow to close."""
        m = self.maybe
        if m and not self.busy and not self.finished and time.time() - m[0] > (900 if self.behind else quiet):
            self.finished = ("done", m[1])
        return bool(self.finished)

    # ---- asking the API

    def call(self, w, system, msgs, tools, opts, live=True, aside=False):
        """
        Asks the API and sees to it that something comes back. A model sometimes only thinks and then sends nothing, or its words are cut off at the
        longest length: that is no answer, so it is asked again, and the last time without long thinking.
        """
        more, whole = [], ""
        for n in range(6):
            last = n >= 2 and not whole  # the last try: without long thinking, and with as little old work as possible
            text, calls, stop, thought = self.once(w, system, (lighter(msgs, self.tag, 10_000, 5_000) if last and self.mode in WHOLE else msgs) + more, tools, {**opts, "effort": "none"} if last else opts, live, aside)
            if calls or not text.strip():
                found = [] if calls else wire.spilled(thought, tools)
            else:
                found = wire.spilled(text, tools)
            if found:
                calls = [{"id": wire.new_id("call_"), "name": a, "args": b} for a, b in found]
            whole += text
            if calls or self.stop:
                return whole, calls
            if text.strip() and stop != "length":
                return whole, []
            if not text.strip() and (whole.strip() or n >= 2):
                break
            if text.strip():  # cut off: it goes on where it stopped
                more = [{"role": "assistant", "text": whole}, {"role": "user", "text": "Your message was cut off at its longest length. Go on exactly where it stopped, without repeating anything."}]
            else:
                self.say({"t": "lane", "n": self.n, "state": "working", "note": "The model sent no words. Asking it again"})
                more = [{"role": "user", "text": "Your last message arrived empty: only thoughts, no words and no tool call. If work is left, call the next tool now. If not, write your answer to the owner now, in plain words."}]
        if not whole.strip():
            whole = thought.strip() if thought.strip() and aside else SILENT
            if not aside:
                self.say({"t": "say", "n": self.n, "d": whole})
                self.last_text = whole
            if live:
                w.text(whole)
        return whole, []

    def once(self, w, system, msgs, tools, opts, live=True, aside=False):
        """One request. Live text goes straight to the harness and the app."""
        if self.gate:
            self.gate.pass_(self, w.ping, self.stopped)
        text, calls, order, stop, thought = "", {}, [], "stop", ""
        waited, guess, used = [0], 0, True

        def waiting(pause, why):
            waited[0] += 1
            self.say({"t": "lane", "n": self.n, "state": "working", "note": f"Waiting: {why}"})
            w.ping()

        try:
            for p in wire.ask_any(self.api, self.model, system, msgs, tools, {"effort": self.effort, **opts, "timeout": self.timeout}, waiting, self.stopped):
                k = p[0]
                if k == "sent":
                    if waited[0]:  # the line is back
                        waited[0] = 0
                        self.say({"t": "lane", "n": self.n, "state": "working", "note": "At work"})
                    self.requests += 1
                    self.bytes += p[1]
                    guess, used = p[1] // 4, False
                    continue
                if self.gate:
                    self.gate.open(self)
                if k == "text":
                    text += p[1]
                    if not aside:
                        self.say({"t": "say", "n": self.n, "d": p[1]})
                    if live:
                        w.text(p[1])
                elif k == "think":
                    thought += p[1]
                    self.say({"t": "think", "n": self.n, "d": p[1]})
                elif k == "stop":
                    stop = p[1]
                elif k == "call":
                    _, i, cid, name, piece = p
                    if i not in calls:
                        calls[i] = {"id": cid or wire.new_id("call_"), "name": "", "args": ""}
                        order.append(i)
                    calls[i]["name"] = calls[i]["name"] or name
                    calls[i]["args"] += piece
                elif k == "usage":
                    used = True
                    w.size = (p[1], p[2], p[3])  # what this one request held: from it the harness knows how full the chat is
                    self.tin += p[1]
                    self.tout += p[2]
                    self.cached += p[3]
        finally:
            if self.gate:
                self.gate.open(self)
        if not used:  # this API gives no numbers: four letters are about one token
            w.size = (guess, (len(text) + sum(len(c["args"]) for c in calls.values())) // 4, 0)
            self.tin += guess
            self.tout += (len(text) + sum(len(c["args"]) for c in calls.values())) // 4
        self.say({"t": "use", "n": self.n, **self.use()})
        if self.stop:
            raise wire.ApiError(0, "Stopped")
        if not aside:
            self.last_text = text or self.last_text
        return text, [calls[i] for i in order if calls[i]["name"]], stop, thought

    def use(self):
        return {"requests": self.requests, "kb": round(self.bytes / 1024, 1), "in": self.tin, "out": self.tout, "cached": self.cached, "alone": round(self.would / 1024, 1)}

    # ---- shared: one prompt and two tools for every harness

    def shared(self, w, msgs, shell):
        if not self.hist:
            pictures = [i for m in msgs if m["role"] == "user" and self.tag in (m.get("text") or "") for i in m.get("images") or []]
            self.hist.append({"role": "user", "text": self.job, "images": pictures})
        closing = None
        for m in msgs:
            c = self.open.pop(m.get("call_id"), None) if m["role"] == "tool" else None
            if c:
                closing = self.result(w, c, m)
        if closing:
            self.finished = ("done", closing)
            w.text(closing)
            return w.end()
        while True:
            self.shorten()
            for t in self.added[self.taken:]:
                self.hist.append({"role": "user", "text": "The owner adds: " + t})
            self.taken = len(self.added)
            text, calls = self.call(w, self.system, self.hist, TOOLS, {}, live=False)
            self.hist.append({"role": "assistant", "text": text, "calls": calls})
            if not calls:
                self.finished = ("done", text.strip())
                w.text(text.strip() or SILENT)
                return w.end()
            sent = 0
            for c in calls:
                step = self.step(c)
                no = self.refused(step)
                if no:
                    self.hist.append({"role": "tool", "text": no, "call_id": c["id"]})
                    continue
                name, args = self.to_harness(shell, step)
                self.open[c["id"]] = step
                w.call(c["id"], name, args)
                sent += 1
            if sent:
                return w.end(getattr(w, "size", None) or (0, 0, 0))

    def step(self, c):
        """Turns a call of the model into a small script the harness can run with its own terminal."""
        try:
            a = json.loads(c["args"] or "{}")
        except ValueError:
            a = {"cmd": "echo 'The call was not valid JSON. Send it again.' >&2; false"}
        self.count += 1
        base = os.path.join(self.dir, f"{self.n}-{self.count}")
        edits = a.get("edits") or ([{"path": a["path"], "old": a.get("old", ""), "new": a.get("new", "")}] if a.get("path") else [])
        if edits:
            with open(base + ".json", "w") as f:
                json.dump(edits, f)
            cmd = f"arin-edit '{base}.json'" + (f" && (\n{a['then']}\n)" if a.get("then") else "")
            names = ", ".join(dict.fromkeys(str(e.get("path")) for e in edits))
            title, kind = f"Edit {names}" + (f", then {a['then']}" if a.get("then") else ""), "edit"
        else:
            cmd = str(a.get("cmd") or a.get("command") or "true")
            title, kind = cmd, "cmd"
        with open(base + ".sh", "w") as f:
            f.write(f"cd '{self.cwd}' || exit 97\nexport ARIN_STEP='{base}' ARIN_KEY='{self.key}'\n(\n{cmd}\n) > '{base}.out' 2>&1 < /dev/null\necho $? > '{base}.rc'\ntail -c 1200 '{base}.out'\nexit 0\n")
        return {"base": base, "cmd": cmd, "title": title, "kind": kind, "done": (a.get("done") or "").strip(), "id": f"{self.n}-{self.count}", "t0": time.time()}

    def refused(self, s):
        """Asks the owner first, only when that is switched on. Returns what the model is told after a no."""
        if self.asks == "never" or s["title"] in self.always or (self.asks == "risky" and not RISKY.search(s["cmd"])):
            return None
        a, note = self.ask("command", s["title"], s["id"])
        if a == "always":
            self.always.add(s["title"])
        if a in ("yes", "always"):
            s["t0"] = time.time()
            return None
        return "The owner said no" + (f": {note}" if note else "") + ". Do not do it another way. Go on without it, or finish and say what is missing."

    def to_harness(self, shell, s):
        self.say({"t": "step", "n": self.n, "id": s["id"], "kind": s["kind"], "title": s["title"][:400], "state": "run"})
        props = (shell["parameters"] or {}).get("properties") or {}
        need = set((shell["parameters"] or {}).get("required") or [])
        run, args, put = f"bash {s['base']}.sh", {}, False
        for k, v in props.items():
            t = v.get("type")
            t = t[0] if isinstance(t, list) else t
            low = k.lower()
            if not put and low in ("command", "cmd", "commandline", "script", "command_line"):
                args[k] = ["bash", f"{s['base']}.sh"] if t == "array" else run
                put = True
            elif low in ("timeout", "timeoutms"):
                args[k] = 3_600_000
            elif low == "yield_time_ms":
                args[k] = 30_000
            elif low == "waitmsbeforeasync":
                args[k] = 10_000
            elif k in need:
                args[k] = v["enum"][0] if v.get("enum") else 10_000 if t in ("integer", "number") else False if t == "boolean" else [] if t == "array" else {} if t == "object" else \
                    self.cwd if any(x in low for x in ("cwd", "dir", "path")) else "Arin step"
        return shell["name"], json.dumps(args)

    def result(self, w, s, m):
        """A step came back. Its output is read from Arin's own file, so no harness can cut or garble it."""
        rc_file, t = s["base"] + ".rc", 0
        while not os.path.exists(rc_file) and not self.stop:
            # The harness's terminal gave up waiting but the command still runs: Arin waits, without asking the model.
            if t == 0 and re.search(r"not found|denied|error|invalid", m.get("text") or "", re.I) and not os.path.exists(s["base"] + ".out"):
                break
            time.sleep(0.2)
            t += 1
            if t % 50 == 0:
                w.ping()
        out, code = m.get("text") or "", 1
        if os.path.exists(s["base"] + ".out"):
            out = open(s["base"] + ".out", errors="replace").read()
        if os.path.exists(rc_file):
            code = int((open(rc_file).read().strip() or "1"))
        out = re.sub(r"\x1b\[[0-9;?]*[ -/]*[@-~]", "", out).replace("\r\n", "\n").strip()
        diff = open(s["base"] + ".diff", errors="replace").read() if os.path.exists(s["base"] + ".diff") else ""
        self.say({"t": "step", "n": self.n, "id": s["id"], "kind": s["kind"], "title": s["title"][:400], "state": "ok" if code == 0 else "fail", "code": code,
                  "out": cap(out, 4000), "diff": diff[:6000], "secs": round(time.time() - s["t0"], 1)})
        said = (cap(out, where=s["base"] + ".out") or "(no output)") + (f"\n(exit {code})" if code else "")
        key = (s["cmd"], out[-300:], code)
        self.same[key] = self.same.get(key, 0) + 1
        if self.same[key] >= 3:
            said += "\n(You did exactly this before with the same result. Try something else, or finish.)"
        self.hist.append({"role": "tool", "text": said, "call_id": next(c["id"] for x in reversed(self.hist) for c in x.get("calls") or [] if c["id"] == m["call_id"])})
        return s["done"] if s["done"] and code == 0 and not self.open else None

    def shorten(self):
        """A long job: old outputs shrink to a line, the newest stay whole."""
        size = sum(len(m.get("text") or "") for m in self.hist)
        if size < 60_000:
            return
        old = [m for m in self.hist if m["role"] == "tool" and len(m["text"]) > 260][:-4]
        for m in old:
            m["text"] = m["text"][:200] + "…(old output, cut)"

    # ---- lean and full: the harness keeps its own tools

    def took(self, msgs):
        """Ends the steps whose results came back with this request."""
        for m in msgs:
            s = self.open.pop(m.get("call_id"), None) if m["role"] == "tool" else None
            if s:
                bad = m.get("bad") or bool(re.search(r"exit(ed with)? code:? [1-9]", (m.get("text") or "")[:400], re.I))
                self.say({"t": "step", "n": self.n, "id": s["id"], "kind": s["kind"], "title": s["title"][:400], "state": "fail" if bad else "ok", "out": cap(m.get("text") or "", 4000), "secs": round(time.time() - s["t0"], 1)})

    def own(self, w, system, msgs, tools, opts):
        if self.mode not in WHOLE:
            keep = KEEP.get(self.hand, set())
            system = (CHAT if getattr(self, "talks", False) else LEAN) + (PATCH_HELP if any(t["name"] == "apply_patch" for t in tools) else "") + "\n" + self.system
            tools = [{**t, "description": first_sentence(t["description"]), "parameters": slim_schema(t["parameters"])}
                     for t in tools if t["name"] in keep or t["name"].startswith("mcp")]
            msgs = [{**m, "text": cap(without_reminders(m.get("text")) if m["role"] == "user" else m.get("text") or "") if m["role"] != "assistant" else m.get("text")} for m in msgs]
            msgs = [m for m in msgs if m["role"] != "user" or m["text"] or m.get("images")]
            if sum(len(m.get("text") or "") for m in msgs) > 24_000:  # what tools gave in earlier turns goes along as a short piece; the words of the chat stay whole
                now = max((i for i, m in enumerate(msgs) if m["role"] == "user"), default=0)
                msgs = [{**m, "text": m["text"][:240] + "…(older output, cut; run it again if you need it)"} if i < now and m["role"] == "tool" and len(m.get("text") or "") > 400 else m for i, m in enumerate(msgs)]
        elif self.mode == "own":
            system = (system + "\n\n" + self.system).strip()
            tools = [t for t in tools if t["name"] not in UNFIT.get(self.hand, ())]
            if size(msgs) > 100_000:
                msgs = lighter(msgs, self.tag)
        elif self.system and self.system not in system:  # the owner's own words go along with the harness's long prompt
            system = (system + "\n\n" + self.system).strip()
        msgs = [{**m, "text": (m.get("text") or "").replace(self.tag, "").strip()} if m["role"] == "user" else m for m in msgs]
        self.took(msgs)
        extra = [{"role": "user", "text": "The owner adds: " + t} for t in self.added]
        while True:
            text, calls = self.call(w, system, msgs + extra, tools, {"max": opts.get("max")})
            if not calls:
                self.maybe = (time.time(), text.strip())
                return w.end(getattr(w, "size", None) or (0, 0, 0))
            if any(re.search(r'"(run_)?in_?background"\s*:\s*true', c["args"] or "", re.I) for c in calls):
                self.behind = True
            told, sent = [], 0
            for c in calls:
                s = self.name_step(c)
                no = self.refused(s)
                if no:
                    told.append({"role": "tool", "text": no, "call_id": c["id"]})
                    continue
                self.open[c["id"]] = s
                self.say({"t": "step", "n": self.n, "id": s["id"], "kind": s["kind"], "title": s["title"][:400], "state": "run"})
                w.call(c["id"], c["name"], c["args"] or "{}")
                sent += 1
            if sent:
                return w.end(getattr(w, "size", None) or (0, 0, 0))
            extra += [{"role": "assistant", "text": text, "calls": calls}] + told

    def name_step(self, c):
        self.count += 1
        try:
            a = json.loads(c["args"] or "{}")
        except ValueError:
            a = {}
        low = {k.lower(): v for k, v in a.items()} if isinstance(a, dict) else {}
        cmd = low.get("command") or low.get("cmd") or low.get("commandline")
        todo = low.get("todos") or low.get("plan") or low.get("steps")
        path = low.get("file_path") or low.get("filepath") or low.get("path") or low.get("targetfile") or low.get("absolutepath")
        if cmd:
            title, kind = " ".join(cmd) if isinstance(cmd, list) else str(cmd), "cmd"
        elif isinstance(todo, list) and todo and all(isinstance(t, dict) for t in todo):  # its own list of what is left
            at = next((t for t in todo if re.search("progress|doing|running", str(t.get("status")))), None)
            title, kind = f"{sum(1 for t in todo if re.search('done|complete', str(t.get('status'))))} of {len(todo)} done" + (": " + str(at.get("content") or at.get("step") or at.get("title") or "") if at else ""), "tool"
        elif re.fullmatch(r"agent|task|subagent|invoke_subagent|spawn_agent", c["name"], re.I):
            title, kind = "Helper: " + str(low.get("description") or low.get("name") or low.get("prompt") or low.get("message") or "")[:120], "tool"
        elif c["name"] == "apply_patch":
            title, kind = "Edit " + ", ".join(re.findall(r"\*\*\* (?:Update|Add|Delete) File: (.+)", str(low.get("input", "")))), "edit"
        elif path:
            kind = "edit" if re.search("edit|write|replace", c["name"], re.I) else "read"
            title = ("Edit " if kind == "edit" else "Read ") + str(path)
        else:
            title, kind = c["name"] + " " + str(low.get("pattern") or low.get("query") or ""), "tool"
        return {"id": f"{self.n}-{self.count}", "title": title.strip(), "cmd": title, "kind": kind, "t0": time.time()}
