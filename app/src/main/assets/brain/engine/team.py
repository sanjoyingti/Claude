"""
Arin Brain, part 5: who does the work.

  one      only the harness the owner picked
  brain    One Brain: the owner's main model answers itself, or hands each job to the harness that suits it, one after another
  all      All at once: every harness works at the same moment, each in its own copy. Same job (the best result wins) or split
  mission  One Brain that keeps going, round after round, until the whole goal is reached
  review   several critics attack a plan before anything is written
  team     One Brain with named members, each with a role, a character and a memory

Only the main model sees the owner's own words. A harness gets a brief in the brain's words, except when the owner picked a
single harness: then it runs on the model the owner chose for it and gets the message itself.
"""
import json
import os
import re
import threading
import time
import uuid

import hands as H
import saver
import space
import wire

NAMES = {**H.NAMES, "arin": "Arin"}
BRAIN = """You are Arin, the assistant in the owner's Android app, and you lead a team of coding agents.
Answer questions yourself, clearly, and as fully as the question needs. When files must be read or changed, commands run, or something built or tested, call `delegate`: that is the only way work gets done.
Give each job to the member that suits it. Write the job in your own words, short but complete: every single requirement exactly as it was asked, nothing left out, simplified or added; the files if you know them; and when it is finished. Never paste the owner's message into it. Use one job unless there really are separate ones.
After work is done you get the results. Then answer the owner: what was done, and what to do next. Never claim something the results don't show."""
DELEGATE = {"name": "delegate", "description": "Give work to the team.", "parameters": {"type": "object", "properties": {
    "jobs": {"type": "array", "items": {"type": "object", "properties": {"to": {"type": "string"}, "job": {"type": "string"}, "big": {"type": "boolean", "description": "true if many files change"}}, "required": ["to", "job"]}}}, "required": ["jobs"]}}
SPLIT = {"name": "split", "description": "Divide the work.", "parameters": {"type": "object", "properties": {
    "parts": {"type": "array", "items": {"type": "object", "properties": {"to": {"type": "string"}, "job": {"type": "string"}}, "required": ["to", "job"]}}}, "required": ["parts"]}}
PICK = {"name": "pick", "description": "Choose the best result.", "parameters": {"type": "object", "properties": {"best": {"type": "string"}, "why": {"type": "string"}}, "required": ["best", "why"]}}


class Stopped(Exception):
    pass


class Chat:
    """One chat: its events, its notes, its project history. Nothing in it is shared with another chat."""
    def __init__(self, cid, base):
        self.id, self.home = cid, os.path.join(base, "chats", re.sub(r"[^\w.-]", "_", cid))
        os.makedirs(os.path.join(self.home, "run"), exist_ok=True)
        self.events, self.cv, self.run, self.answers, self.always = [], threading.Condition(), None, {}, set()
        self.file = os.path.join(self.home, "events.jsonl")
        if os.path.exists(self.file):
            with open(self.file) as f:
                for r in f:
                    try:
                        self.events.append(json.loads(r))
                    except ValueError:
                        pass
            self.events = self.events[-4000:]
        self.seq = self.events[-1]["i"] if self.events else 0
        self.state = self._load()

    def _load(self):
        try:
            return json.load(open(os.path.join(self.home, "state.json")))
        except (OSError, ValueError):
            return {"notes": [], "turns": [], "used": {}, "base": None, "tries": {}}

    def save(self):
        tmp = os.path.join(self.home, "state.json.tmp")
        with open(tmp, "w") as f:
            json.dump(self.state, f, ensure_ascii=False)
        os.replace(tmp, os.path.join(self.home, "state.json"))

    def emit(self, e):
        with self.cv:
            self.seq += 1
            e = {**e, "i": self.seq, "at": round(time.time(), 2)}
            last = self.events[-1] if self.events else None
            # Streamed words are joined, so a long answer is a few events and not thousands.
            words = e["t"] in ("say", "think", "text")
            if last and words and last["t"] == e["t"] and last.get("n") == e.get("n") and len(last["d"]) < 400 and e["at"] - last["at"] < 0.4:
                last["_"].append((self.seq, len(last["d"])))
                last["d"] += e["d"]
                last["i"] = self.seq
            else:
                self.events.append({**e, "_": [(self.seq, 0)]} if words else e)
            self.cv.notify_all()
        if e["t"] not in ("say", "think", "text", "use"):
            with open(self.file, "a") as f:
                f.write(json.dumps(e, ensure_ascii=False) + "\n")

    def since(self, i, wait):
        end = time.time() + wait
        with self.cv:
            while self.seq <= i and time.time() < end:
                self.cv.wait(max(0.05, end - time.time()))
            return [self.fresh(e, i) for e in self.events if e["i"] > i], self.seq

    @staticmethod
    def fresh(e, i):
        """A joined event for a reader who has had a part of it already: only the words that are new to it."""
        if "_" not in e:
            return e
        at = next((o for s, o in e["_"] if s > i), 0)
        return {**{k: v for k, v in e.items() if k != "_"}, "d": e["d"][at:]}

    def note(self, line):
        self.state["notes"] = (self.state["notes"] + [re.sub(r"\s+", " ", line).strip()[:400]])[-24:]
        self.save()

    def notes(self):
        out, size = [], 0
        for r in reversed(self.state["notes"]):
            size += len(r)
            if size > 2400:
                break
            out.append("- " + r)
        return "\n".join(reversed(out))

    def ask(self, kind, title, ref="", options=None, body=""):
        """Asks the owner and waits. Returns (answer, note)."""
        a = uuid.uuid4().hex[:8]
        self.emit({"t": "ask", "id": a, "kind": kind, "title": title, "ref": ref, "options": options or [], "body": body})
        while a not in self.answers:
            if not self.run or self.run.stop:
                self.emit({"t": "asked", "id": a, "answer": "stopped"})
                return "no", "stopped"
            time.sleep(0.1)
        ans, note = self.answers.pop(a)
        self.emit({"t": "asked", "id": a, "answer": ans, "note": note})
        return ans, note


class Quiet:
    """Stands in for a harness when Arin does a small job itself with the same prompt and tools."""
    headers = {}

    def __init__(self):
        self.calls = []

    def text(self, s): pass
    def ping(self): pass
    def end(self, usage=None): pass
    def fail(self, code, says): pass

    def call(self, i, name, args):
        self.calls.append((i, json.loads(args)["command"]))


class Run(threading.Thread):
    def __init__(self, chat, r, engine):
        super().__init__(daemon=True, name="run-" + chat.id)
        self.c, self.r, self.e, self.stop, self.id = chat, r, engine, False, uuid.uuid4().hex[:8]
        self.lines, self.procs, self.halt, self.missing = [], {}, set(), False
        self.text = (r.get("text") or "").strip()
        self.project = r.get("project") or os.path.join(chat.home, "work")
        os.makedirs(self.project, exist_ok=True)
        self.n = 0
        self.t0 = time.time()

    # ---------------------------------------------------------------- the frame

    def run(self):
        c, r = self.c, self.r
        way = r.get("way", "brain")
        c.emit({"t": "start", "run": self.id, "way": way, "text": self.text[:300]})
        ok, answer = True, ""
        try:
            self.sp = space.Space(self.project, c.home)
            self.base = self.sp.point(self.text[:80] or "message")
            c.emit({"t": "point", "id": self.base})
            c.state["base"], c.state["tries"] = self.base, {}
            answer = {"one": self.single, "all": self.everyone, "review": self.review}.get(way, self.lead)()
        except Stopped:
            ok, answer = False, ""
            c.emit({"t": "note", "d": "Stopped."})
        except (wire.ApiError, RuntimeError, OSError) as x:
            ok, answer = False, str(x)
        except Exception as x:  # a fault in Arin itself: say it plainly instead of hanging
            import traceback
            with open(os.path.join(c.home, "fault.txt"), "a") as f:
                f.write(traceback.format_exc() + "\n")
            ok, answer = False, f"Arin stopped on a fault of its own: {type(x).__name__}: {x}"
        for p in list(self.procs.values()):
            H.end(p)
        self.count()
        now = None
        try:
            now = self.sp.point("after: " + self.text[:70])
            files = self.sp.changed(self.base, now)
            if files:
                c.emit({"t": "changed", "files": [[a, b] for a, b in files[:200]], "from": self.base, "to": now})
        except (RuntimeError, OSError, AttributeError):
            pass
        if self.text and ok:
            c.state["turns"] = (c.state["turns"] + [{"n": (c.state["turns"][-1].get("n", len(c.state["turns"])) if c.state["turns"] else 0) + 1, "u": self.text[:1500], "a": saver.recall(answer)[:2400]}])[-10:]
        c.save()
        c.emit({"t": "answer", "text": answer, "ok": ok})
        c.emit({"t": "end", "ok": ok, "secs": round(time.time() - self.t0, 1)})
        if c.run is self:
            c.run = None

    def check(self):
        if self.stop:
            raise Stopped()

    def halt_all(self):
        self.stop = True
        for x in self.lines:
            x.stop = True
        for p in list(self.procs.values()):
            H.end(p)

    def halt_one(self, n):
        self.halt.add(n)
        for x in self.lines:
            if x.n == n:
                x.stop = True
        if n in self.procs:
            H.end(self.procs[n])

    def count(self):
        """Adds what this message used to the chat's own count and to the day's."""
        t = {"requests": 0, "kb": 0.0, "in": 0, "out": 0, "cached": 0, "alone": 0.0}
        for x in self.lines:
            for k, v in x.use().items():
                t[k] += v
        t = {k: round(v, 1) for k, v in t.items()}
        self.c.emit({"t": "total", **t})
        self.e.used(t, self.c.id)

    # ---------------------------------------------------------------- the owner's settings

    def cfg(self, h):
        """Which API, model or login this harness uses. Unless the owner chose otherwise: the same as the brain."""
        b, o = self.r.get("brain") or {}, (self.r.get("hands") or {}).get(h) or {}
        login = bool(o.get("login")) and h != "arin"
        api = self.e.apis.get(o.get("api") or b.get("api") or "")
        return {"login": login, "api": api, "model": o.get("model") or (b.get("model") if not o.get("api") or o.get("api") == b.get("api") else "") or "", "effort": o.get("effort") or self.r.get("effort") or None}

    def team(self):
        """The harnesses that may work now: switched on, installed, and with an API or a login."""
        want = [h for h in self.r.get("use") or H.ORDER if h in NAMES]
        have = [h for h in want if h == "arin" or self.e.hands.path(h)]
        gone = [h for h in want if h not in have]
        if gone and self.r.get("way") in ("all", "review") and not self.missing:
            self.missing = True  # said once, and only where the owner asked for all of them
            self.c.emit({"t": "missing", "hands": gone})
        return have or ["arin"]

    def rules(self, h, mode, notes, extra=""):
        s = saver.RULES if mode == "shared" else saver.OWN if mode in saver.WHOLE else "" if not self.cfg(h)["login"] else saver.CHAT if self.r.get("way") == "one" else saver.LEAN
        ctx = self.standing()
        before = self.c.notes()
        if mode in saver.WHOLE:
            s += "\n\n" + (self.r.get("rules") or saver.SUMMARY).strip()
            extra = "" if extra == saver.SUMMARY else extra
            if getattr(self, "whole", False) or not self.c.state["turns"]:  # it remembers this chat by itself; a text that never changes is also cheaper
                before = ""
        parts = [s, "THE OWNER'S STANDING INSTRUCTIONS\n" + ctx if ctx else "", "WHAT HAPPENED BEFORE IN THIS CHAT\n" + before if before else "", "PROJECT NOTES\n" + notes if notes else "", extra]
        return "\n\n".join(p for p in parts if p)

    def standing(self):
        """The owner's own instructions, with today's date and other words filled in."""
        t = (self.r.get("context") or "").strip()
        for k, v in {"date": time.strftime("%d %B %Y"), "time": time.strftime("%H:%M"), "project": os.path.basename(self.project), "phone": self.r.get("phone", "")}.items():
            t = t.replace("{" + k + "}", v)
        facts = [f for f in self.r.get("facts") or [] if f]
        return t + ("\nFacts about the owner: " + "; ".join(facts)[:1500] if facts else "")

    # ---------------------------------------------------------------- one harness, one job

    def job(self, h, text, cwd=None, mode=None, gate=None, notes="", who=None, angle="", again=False, pictures=None, effort=None, quiet=False, final=False):
        """
        Runs one job and waits for it. Returns {"ok", "text", "n", "hand", "line"}.
        The harness program does the work; if its program hangs although its command is done, Arin finishes the job in its place.
        """
        self.check()
        self.n += 1
        n, c, cwd = self.n, self.cfg(h), cwd or self.project
        mode = "shared" if h == "arin" else mode or self.r.get("saver") or "lean"
        if not c["login"] and not c["api"]:
            raise RuntimeError("No Custom API is chosen. Pick one, or switch this harness to its login.")
        if not c["login"] and not c["model"]:
            raise RuntimeError(f"Pick a model for {c['api'].get('name') or 'your API'} first.")
        tag = f"[arin job {self.id}-{n}]"
        body = text.strip() if (mode in saver.WHOLE or mode == "lean" and self.r.get("way") == "one") and not angle else ("JOB: " + text + (f"\nYOUR WAY: {angle}" if angle else "")).strip()
        name = who or NAMES[h]
        line = saver.Line(uuid.uuid4().hex, h, n, cwd, os.path.join(self.c.home, "run"), c["api"], c["model"], mode, self.rules(h, mode, notes, saver.SUMMARY if final else ""), body, self.c.emit,
                          lambda k, t, ref: self.c.ask(k, t, ref, body=name), tag, effort or c["effort"], gate, self.r.get("ask") or "never", self.r.get("timeout") or 900, self.c.always)
        line.chat, line.talks = self.c.id, self.r.get("way") == "one"
        self.lines.append(line)
        self.e.lines[line.key] = line
        self.c.emit({"t": "lane", "n": n, "hand": h, "who": name, "state": "working", "note": "Starting", "job": text[:300], "login": c["login"], "model": c["model"]})
        t0, p = time.time(), None
        try:
            if h == "arin":
                self.alone(line, pictures)
            else:
                for turn in range(3):
                    p = self.e.hands.start(h, tag + "\n" + (body if mode != "shared" or c["login"] else text), line, os.path.join(self.c.home, "homes", h), cwd, c["login"], c["model"], again, mode,
                                           line.system, self.r.get("mcp") if mode != "shared" else None, effort or c["effort"])
                    self.procs[n] = p
                    if c["login"] and h in ("claude", "codex"):
                        threading.Thread(target=self.e.hands.follow, args=(p, line, self.c.emit), daemon=True).start()
                    self.watch(p, line, c["login"])
                    if h == "dsh" and mode != "shared":
                        H.keep_session(p, os.path.join(self.c.home, "homes", h))
                    silent = not c["login"] and not line.requests and not line.maybe and p.poll() is not None  # it closed without a single word to the API
                    if turn == 2 or self.stop or line.stop or line.finished or not (silent or H.crashed(p)):
                        break
                    self.c.emit({"t": "lane", "n": n, "state": "working", "note": "The program crashed. Starting it again"})
            self.check()
            if line.stop:
                self.c.emit({"t": "lane", "n": n, "hand": h, "who": name, "state": "stopped", "note": "Stopped", "secs": round(time.time() - t0, 1)})
                return {"ok": False, "text": "stopped", "n": n, "hand": h, "line": line, "stopped": True}
            if line.maybe and not line.finished:
                line.finished = ("done", line.maybe[1])
            if p and not line.finished and (c["login"] or p.returncode == 0 and line.requests):
                line.finished = ("done" if p.returncode == 0 else "error", H.last_words(p))
            if not line.finished:
                tail = open(p.log, errors="replace").read()[-600:].strip() if p else ""
                line.finished = ("error", f"{name} stopped before it was done. " + re.sub(r"\s+", " ", tail)[-300:])
            ok, said = line.finished[0] == "done", line.finished[1] or line.last_text
            self.c.emit({"t": "lane", "n": n, "hand": h, "who": name, "state": "done" if ok else "failed", "note": saver.first_sentence(saver.did(said), 120) or ("Finished" if ok else "It stopped"), "secs": round(time.time() - t0, 1)})
            if not quiet:
                self.e.score(h, "ok" if ok else "bad")
            return {"ok": ok, "text": said, "n": n, "hand": h, "line": line, "who": name}
        finally:
            self.procs.pop(n, None)
            if p and p.poll() is None:
                threading.Thread(target=self._let_go, args=(p,), daemon=True).start()

    @staticmethod
    def _let_go(p):
        """The job is done; the program gets a moment to close by itself."""
        time.sleep(2)
        H.end(p)

    def watch(self, p, line, login):
        """Waits for the job, not for the program: a finished job doesn't wait for a program that is slow to close."""
        while p.poll() is None:
            if self.stop or line.stop:
                line.stop = True
                H.end(p)
                return
            if not login and line.over(12):
                return
            if line.mode == "shared" and line.open and not line.lock.locked():
                late = [s for s in list(line.open.values()) if os.path.exists(s["base"] + ".rc") and time.time() - os.path.getmtime(s["base"] + ".rc") > 12]
                if late and len(late) == len(line.open):
                    self.c.emit({"t": "lane", "n": line.n, "state": "working", "note": "The program hangs, Arin finishes the job"})
                    H.end(p)
                    self.alone(line)
                    return
            time.sleep(0.1)
        if line.mode == "shared" and not login and not line.finished and line.requests:
            self.alone(line)  # it closed too early, with the job half done

    def alone(self, line, pictures=None):
        """The job without a harness program: the same prompt, tools and rules, straight from Arin. Also the built-in harness."""
        shell = {"name": "sh", "parameters": {"properties": {"command": {"type": "string"}}, "required": ["command"]}}
        back = [{"role": "tool", "call_id": i, "text": ""} for i in list(line.open)]
        if pictures and not line.hist:
            line.hist.append({"role": "user", "text": line.job, "images": pictures})
        while not line.finished and not line.stop and not self.stop:
            w = Quiet()
            try:
                with line.lock:
                    line.shared(w, back, shell)
            except wire.ApiError as e:
                if not line.stop:
                    line.finished = ("error", str(e)[:400])
                return
            back = []
            for i, cmd in w.calls:
                p = self.e.spawn(cmd, line)
                H.wait_for(p, line.stopped)
                back.append({"role": "tool", "call_id": i, "text": ""})

    # ---------------------------------------------------------------- the brain

    def think(self, system, msgs, tools=(), live=True, effort=None):
        """Asks the main model. Words go to the owner live. Returns (text, [(tool, input)])."""
        self.check()
        b = self.r.get("brain") or {}
        if b.get("login"):
            return self.think_login(b, system, msgs, tools, live)
        api = self.e.apis.get(b.get("api") or "")
        if not api or not b.get("model"):
            raise RuntimeError("Choose your Custom API and a model first (or a login) under “Who does the work”.")
        text, calls, sent = "", {}, 0
        line = next((x for x in self.lines if x.n == 0), None)
        if line is None:
            line = saver.Line("brain", "arin", 0, self.project, os.path.join(self.c.home, "run"), api, b["model"], "shared", "", "", self.c.emit, None, "", None)
            self.lines.append(line)
        used = False
        for p in wire.ask_any(api, b["model"], system, msgs, list(tools), {"effort": effort or self.r.get("effort"), "timeout": self.r.get("timeout") or 900},
                              lambda s, why: self.c.emit({"t": "note", "d": f"Waiting: {why}"}), lambda: self.stop):
            if p[0] == "sent":
                sent = p[1]
                line.requests += 1
                line.bytes += sent
                line.would += sent
            elif p[0] == "text":
                text += p[1]
                if live:
                    self.c.emit({"t": "text", "d": p[1]})
            elif p[0] == "think" and live:
                self.c.emit({"t": "think", "n": 0, "d": p[1]})
            elif p[0] == "call":
                calls.setdefault(p[1], [p[3], ""])
                calls[p[1]][0] = calls[p[1]][0] or p[3]
                calls[p[1]][1] += p[4]
            elif p[0] == "usage":
                used = True
                line.tin, line.tout, line.cached = line.tin + p[1], line.tout + p[2], line.cached + p[3]
        if not used:
            line.tin, line.tout = line.tin + sent // 4, line.tout + len(text) // 4
        self.c.emit({"t": "use", "n": 0, **line.use()})
        self.check()
        out = []
        for name, args in calls.values():
            try:
                out.append((name, json.loads(args or "{}")))
            except ValueError:
                pass
        return text.strip(), out

    def think_login(self, b, system, msgs, tools, live):
        """The brain on the owner's Claude or ChatGPT login: the same question through that harness, without tools."""
        h = "codex" if b["login"] == "codex" else "claude"
        if tools:
            system += "\n\nTo use " + " or ".join(t["name"] for t in tools) + ", answer with only this block:\n```arin\n{\"tool\": \"" + tools[0]["name"] + "\", \"input\": " + json.dumps(tools[0]["parameters"]["properties"]) + "}\n```"
        talk = "\n\n".join(("OWNER: " if m["role"] == "user" else "YOU: ") + (m.get("text") or "") for m in msgs)
        line = saver.Line(uuid.uuid4().hex, h, 0, self.project, os.path.join(self.c.home, "run"), None, b.get("model") or "", "lean", system, talk, lambda e: None, None, "")
        p = self.e.hands.start(h, talk, line, os.path.join(self.c.home, "homes", h + "-brain"), os.path.join(self.c.home, "run"), True, b.get("model") or "", False, "lean", system)
        self.procs[0] = p
        t = threading.Thread(target=self.e.hands.follow, args=(p, line, lambda e: None), daemon=True)
        t.start()
        H.wait_for(p, lambda: self.stop)
        t.join(3)
        self.procs.pop(0, None)
        self.check()
        self.lines.append(line)
        if not line.finished or line.finished[0] == "error":
            raise RuntimeError((line.finished or ("", ""))[1] or H.last_words(p) or f"{NAMES[h]} did not answer")
        text = line.finished[1] or ""
        m = wire.BLOCK.search(text) if tools else None
        if m:
            try:
                j = json.loads(m[1])
                return text[:m.start()].strip(), [(j.get("tool"), j.get("input") or {})]
            except ValueError:
                pass
        if live and text:
            self.c.emit({"t": "text", "d": text})
        return text, []

    def talk(self):
        """What was said before in this chat, short, for the main model only."""
        out = []
        for t in self.c.state["turns"][-6:]:
            out += [{"role": "user", "text": saver.cap(t["u"], 700)}, {"role": "assistant", "text": saver.cap(t["a"] or "(done)", 2000 if t is self.c.state["turns"][-1] else 600)}]
        return out

    def members(self):
        """Who can be given work: the harnesses, or the named members of a team."""
        ms = self.r.get("members") or []
        if ms:
            return [{"name": m["name"], "hand": m.get("hand") if m.get("hand") in self.team() else self.team()[0], "good": m.get("role", ""), "way": ". ".join(x for x in (m.get("character"), "Remember: " + m["memory"] if m.get("memory") else "") if x)} for m in ms]
        s = self.e.scores
        return [{"name": NAMES[h], "hand": h, "good": H.GOOD_AT.get(h, "small jobs, no extra program") + (f" (so far {s[h].get('ok', 0)} good, {s[h].get('bad', 0)} not)" if s.get(h) else ""), "way": ""} for h in self.team()]

    @staticmethod
    def find(ms, name):
        low = (name or "").lower().replace(" ", "")
        return next((m for m in ms if m["name"].lower().replace(" ", "") == low or m["hand"] == low), None) or next((m for m in ms if low and (low in m["name"].lower().replace(" ", "") or m["name"].lower().split()[0] in low)), None) or ms[0]

    def lead(self):
        """One Brain, a mission or a team."""
        way, ms = self.r.get("way"), self.members()
        files = space.walk(self.project, 400)
        shown = ", ".join(files[:60]) + (f" … and {len(files) - 60} more" if len(files) > 60 else "")
        system = "\n\n".join(x for x in (BRAIN, self.r.get("persona") or "", "THE TEAM\n" + "\n".join(f"- {m['name']}: {m['good']}" for m in ms), "THE OWNER'S STANDING INSTRUCTIONS\n" + self.standing() if self.standing() else "",
                                       "WHAT THE TEAM DID IN THIS CHAT\n" + self.c.notes() if self.c.notes() else "", f"THE PROJECT ({os.path.basename(self.project)})\n{shown}" if files else "There are no project files yet.",
                                       "This is a mission: keep giving work until the whole goal is reached and checked, then answer." if way == "mission" else "") if x)
        msgs = self.talk() + [{"role": "user", "text": self.text, "images": self.pictures()}]
        rounds = 0
        while True:
            text, calls = self.think(system, msgs, [DELEGATE])
            jobs = [j for name, a in calls if name == "delegate" for j in a.get("jobs") or [] if isinstance(j, dict) and j.get("job")]
            if not jobs:
                return text or "I have nothing to add."
            rounds += 1
            if text:
                self.c.emit({"t": "said", "text": text})
            self.c.emit({"t": "plan", "jobs": [{"to": self.find(ms, j.get("to"))["name"], "job": j["job"][:300]} for j in jobs]})
            alone = len(jobs) == 1 and way != "mission" and rounds == 1  # its own last words are then the answer
            results = [self.careful(j, ms, alone) for j in jobs]
            if alone and results[0]["ok"]:
                return self.closing(results[0])  # its own summary is the answer: no extra request
            facts = "\n".join(f"{r['who']}: {'finished' if r['ok'] else 'NOT finished'}. {saver.cap(saver.did(r['text']), 900)}" + (f" Tests: {r['tests']['ok']} of {r['tests']['all']} pass." if r.get("tests") else "") for r in results)
            msgs += [{"role": "assistant", "text": (text + "\n" if text else "") + "(I gave this work to: " + "; ".join(f"{j.get('to')}: {j['job'][:200]}" for j in jobs) + ")"},
                     {"role": "user", "text": "RESULTS\n" + facts + ("\nGive more work if the goal is not reached yet, else answer the owner.\n" if way == "mission" or not all(r["ok"] for r in results) else "\nNow answer the owner.\n") + saver.SUMMARY}]

    def closing(self, r):
        t = r["text"].strip() or "Done."
        if r.get("tests"):
            t = saver.add_did(t, f"The project's own tests: {r['tests']['ok']} of {r['tests']['all']} pass.")
        if r.get("look"):
            t = saver.add_did(t, f"{r['look']} looked at the work as well.")
        return t

    def careful(self, j, ms, final=False):
        """One job with everything around it: the next harness takes over if one gets stuck, and a second one looks at big changes."""
        first = self.find(ms, j.get("to"))
        order = [first] + [m for m in ms if m["hand"] != first["hand"]][:2]
        trouble, r = "", None
        for m in order:
            before = self.sp.point("before " + m["name"])
            notes = space.notes(self.project, j["job"] + " " + trouble, 9000) if (self.r.get("saver") or "lean") not in saver.WHOLE else ""
            r = self.job(m["hand"], j["job"] + (f"\nWhat was tried already and did not work: {trouble}" if trouble else ""), notes=notes, who=m["name"], angle=m["way"], pictures=self.pictures(), final=final)
            self.check()
            r["changed"] = self.sp.changed(before)
            if r["ok"]:
                break
            if r.get("stopped"):
                return r
            trouble = saver.cap(r["text"], 500)
            self.c.note(f"{r.get('who')} did not manage: {j['job'][:120]} ({trouble[:160]})")
            if m is not order[-1]:
                self.c.emit({"t": "note", "d": f"{m['name']} got stuck. {order[order.index(m) + 1]['name']} takes over."})
        if r["ok"] and r["changed"]:
            r["tests"] = self.tests(self.project, r["n"])
            if r["tests"] and not r["tests"]["pass"]:
                fix = self.job(r["hand"], "The project's own tests fail after the last change. Find out why and fix it.\n" + saver.cap(r["tests"]["out"], 1500), notes=space.notes(self.project, r["tests"]["out"], 6000), who=r.get("who"))
                if fix["ok"]:
                    r["text"] = saver.add_did(r["text"], "The tests showed a mistake first. It is fixed: " + saver.first_sentence(saver.did(fix["text"]), 220))
                    r["tests"] = self.tests(self.project, fix["n"])
            look = self.r.get("look") or "big"
            lines = len(self.sp.diff(before).splitlines())
            if look == "always" or (look == "big" and (len(r["changed"]) > 3 or lines > 120 or j.get("big"))):
                self.second(r, before, j, ms)
        self.c.note(f"{r.get('who')}: {j['job'][:140]} -> {saver.did(r['text'])[:220]}" + (f" [{', '.join(f for _, f in r['changed'][:6])}]" if r.get("changed") else ""))
        return r

    def second(self, r, before, j, ms):
        """Another harness looks at the change; the one that wrote it never marks its own work."""
        other = next((m for m in ms if m["hand"] != r["hand"]), None)
        if not other:
            return
        q = ("Look at this change as a careful reviewer. Do not change any file. The job was: " + j["job"] + "\nTHE CHANGE\n" + saver.cap(self.sp.diff(before), 9000) +
             "\nAnswer with OK if it is right. Else list only real mistakes, one line each, with the file and what to do.")
        v = self.job(other["hand"], q, who=other["name"], quiet=True)
        if v["ok"] and not re.match(r"\W*ok\b", v["text"], re.I) and len(v["text"]) > 12:
            self.c.emit({"t": "note", "d": f"{other['name']} found something. {r.get('who')} fixes it."})
            fix = self.job(r["hand"], "A reviewer looked at your last change. Fix what is really wrong and leave the rest:\n" + saver.cap(v["text"], 1500), notes=space.notes(self.project, v["text"], 6000), who=r.get("who"))
            if fix["ok"]:
                r["text"] = saver.add_did(r["text"], "After the second look: " + saver.first_sentence(saver.did(fix["text"]), 220))
        if v["ok"]:
            r["look"] = other["name"]

    def tests(self, folder, n):
        self.check()
        t = space.quick_tests(folder)
        if t:
            self.c.emit({"t": "tests", "n": n, "ok": t["ok"], "all": t["all"], "pass": t["pass"], "cmd": t["cmd"], "out": t["out"][-1500:]})
        return t

    def pictures(self):
        return [(p["mime"], p["data"]) for p in self.r.get("images") or []]

    # ---------------------------------------------------------------- one harness

    def single(self):
        h = self.r.get("hand") or self.team()[0]
        if h != "arin" and not self.e.hands.path(h):
            raise RuntimeError(f"{NAMES[h]} is not installed yet. Open Harnesses and tap Install.")
        mode = self.r.get("saver") or "lean"
        text, c = self.text, self.cfg(h)
        turns, knows = self.c.state["turns"], self.c.state.setdefault("knows", {})
        now = turns[-1]["n"] if turns and "n" in turns[-1] else len(turns)
        used = h in knows if turns and "n" in turns[-1] else self.c.state["used"].get(h)
        self.whole = bool(used) and knows.get(h) == now  # its own memory holds all of this chat
        if mode == "shared" or h == "arin" or turns and not self.whole:  # it starts fresh, or others worked in between: it gets the last words of the chat
            old = "\n".join(f"Owner: {saver.cap(t['u'], 300)}\nYou: {saver.cap(t['a'], 1200)}" for t in self.c.state["turns"][-3:])
            text = (f"(Earlier in this chat)\n{old}\n(Now)\n" if old else "") + text
        notes = space.notes(self.project, self.text, 9000) if mode == "shared" or h == "arin" else ""
        r = self.job(h, text, mode=mode, notes=notes, again=bool(used), pictures=self.pictures(), final=True)
        self.c.state["used"][h] = True
        if mode != "shared" and h != "arin":
            knows[h] = now + 1
        if not r["ok"] and not r.get("stopped"):
            raise RuntimeError(r["text"])
        self.check()
        return r["text"] or "Done."

    # ---------------------------------------------------------------- all at once

    def everyone(self):
        team = self.team()
        if self.r.get("share") == "split" and len(team) > 1:
            return self.parts(team)
        mode = self.r["saver"] if self.r.get("saver") in saver.WHOLE else "shared" if (self.r.get("saver") or "shared") == "shared" else "lean"
        notes = space.notes(self.project, self.text, 12_000) if mode not in saver.WHOLE else ""
        # Only the main model sees the owner's words: other models get the job in the brain's words, once for all of them.
        text = self.text
        b = self.r.get("brain") or {}
        if any(self.cfg(h)["login"] or self.cfg(h)["model"] != b.get("model") for h in team):
            text, _ = self.think("Rewrite the owner's request as a clear job for coding agents, in your own words, as short as it can be without losing a single requirement. Change, simplify or add nothing. Answer with the job only.\n\nWHAT HAPPENED BEFORE\n" + self.c.notes(),
                                 self.talk() + [{"role": "user", "text": self.text}], live=False)
        elif self.c.state["turns"]:
            text = "(Earlier) " + saver.cap(self.c.state["turns"][-1]["u"], 300) + " -> " + saver.cap(self.c.state["turns"][-1]["a"], 900) + "\n(Now) " + text
        gate = saver.Gate() if mode == "shared" and len(team) > 1 else None
        self.c.emit({"t": "all", "hands": team, "share": "same", "saver": mode})
        res, lock, winner = {}, threading.Lock(), []
        effort = self.r.get("effort") or ("low" if mode == "shared" else None)

        def one(h, d):
            try:
                r = self.job(h, text, cwd=d, mode=mode, gate=gate, notes=notes, angle=saver.ANGLES.get(h, ""), pictures=self.pictures(), effort=effort)
                if r["ok"]:
                    r["at"] = self.sp.keep(h)
                    r["files"] = self.sp.changed(self.base, r["at"])
                    r["size"] = len(self.sp.diff(self.base, r["at"]).splitlines())
                    r["tests"] = self.tests(d, r["n"]) if r["files"] else None
                    self.c.emit({"t": "lane", "n": r["n"], "state": "done", "files": len(r["files"]), "at": r["at"]})
                    if self.r.get("first", True) and r["tests"] and r["tests"]["pass"]:
                        with lock:
                            if not winner:
                                winner.append(h)
                                rest = [x for x in self.lines if x.n and not x.finished and not x.stop and x.hand != h]
                                for x in rest:  # one already passes every test: the others need not go on using credit
                                    self.halt_one(x.n)
                res[h] = r
            except Stopped:
                pass
            except (wire.ApiError, RuntimeError, OSError) as x:
                res[h] = {"ok": False, "text": str(x), "hand": h, "n": 0, "who": NAMES[h]}
                self.c.emit({"t": "note", "d": f"{NAMES[h]}: {str(x)[:300]}"})

        dirs = {h: self.sp.copy(h, self.base) for h in team}
        ts = [threading.Thread(target=one, args=(h, dirs[h]), daemon=True) for h in team]
        for t in ts:
            t.start()
        while any(t.is_alive() for t in ts) and not getattr(self, "enough", False):
            time.sleep(0.1)
            self.check()
        if getattr(self, "enough", False):  # the owner doesn't want to wait for the slow ones
            for x in self.lines:
                if x.n and not x.finished:
                    self.halt_one(x.n)
            for t in ts:
                t.join(6)
        good = [res[h] for h in team if h in res and res[h].get("ok")]
        if not good:
            raise RuntimeError("None of them managed it. " + " ".join(f"{r.get('who')}: {r['text'][:160]}" for r in list(res.values())))
        self.c.state["tries"] = {r["hand"]: r["at"] for r in good if r.get("files")}
        made = [r for r in good if r.get("files")]
        if not made:
            return self.one_answer(good)
        best, why = self.choose(made)
        others = [r for r in made if r is not best]
        self.c.emit({"t": "pick", "n": best["n"], "hand": best["hand"], "why": why, "tries": [{"hand": r["hand"], "n": r["n"], "files": len(r["files"])} for r in made]})
        self.e.score(best["hand"], "pick")
        head = f"{NAMES[best['hand']]}'s result is the best of {len(good)}: {why}\n\n{best['text']}" if len(good) > 1 else best["text"]
        if self.r.get("apply") == "ask":
            a, _ = self.c.ask("apply", f"Use {NAMES[best['hand']]}'s change?", str(best["n"]), [r["hand"] for r in [best] + others] + ["no"], head)
            if a in ("no", "stopped"):
                self.clean(team)
                return self.wrap(head + "\n\nNothing in your project was changed.", best, "The owner looked at the results and chose to use none of them, so the project is as it was.")
            best = next((r for r in made if r["hand"] == a), best)
        done, clash = self.sp.join(self.base, [best["at"]])
        self.c.emit({"t": "applied", "hand": best["hand"], "files": done, "clash": clash})
        self.c.note(f"All at once: {NAMES[best['hand']]} won ({why}): {saver.did(best['text'])[:240]} [{', '.join(done[:6])}]")
        self.clean(team)
        return self.wrap(head, best, f"{len(good)} agents tried it at the same time, each in its own copy. The result of {NAMES[best['hand']]} is in the project now: {why} Changed: {', '.join(done[:20])}.")

    def wrap(self, head, r, facts):
        """The summary that ends every task, written once by the main model from the facts: one small request instead of one per harness.
        If it can't be asked, the app writes one from the steps, without any AI."""
        self.c.emit({"t": "text", "d": head + "\n\n"})
        try:
            text, _ = self.think("A job for the owner is finished. From the facts alone, write only the parts below, as the end of the answer, as if you had done the work yourself.\n" + saver.SUMMARY,
                                 [{"role": "user", "text": "THE JOB\n" + self.text[:1500] + "\n\nTHE FACTS\n" + facts + "\n" + saver.cap(r["text"], 1200) + (f"\nTests: {r['tests']['ok']} of {r['tests']['all']} pass." if r.get("tests") else "")}], effort="low")
        except (wire.ApiError, RuntimeError, OSError):
            text = ""
        return head + ("\n\n" + text if text else "")

    def clean(self, team):
        for h in team:
            self.sp.drop(h)

    def choose(self, made):
        """Tests decide first, then the smaller change. The brain is asked only when the phone can't tell."""
        if len(made) == 1:
            return made[0], "it was the only one with a change"
        t = [r for r in made if r.get("tests")]
        if t:
            top = max((r["tests"]["pass"], r["tests"]["ok"]) for r in t)
            best = sorted((r for r in t if (r["tests"]["pass"], r["tests"]["ok"]) == top), key=lambda r: (len(r["files"]), r["size"]))
            b = best[0]
            return b, f"{b['tests']['ok']} of {b['tests']['all']} tests pass and it changes {len(b['files'])} file{'s' if len(b['files']) != 1 else ''}."
        trees = {}
        for r in made:
            trees.setdefault(self.sp.git("rev-parse", r["at"] + "^{tree}"), []).append(r)
        same = max(trees.values(), key=len)
        if len(same) > len(made) / 2:
            return same[0], f"{len(same)} of {len(made)} came to exactly the same result."
        rows = "\n\n".join(f"### {r['hand']}\nsays: {r['text'][:400]}\n{saver.cap(self.sp.diff(self.base, r['at']), 2600)}" for r in made)
        _, calls = self.think("Compare these changes for the same job and call pick with the best one: right first, then complete, then small. `why` is one plain sentence for the owner.", [{"role": "user", "text": "THE JOB\n" + self.text[:1500] + "\n\n" + rows}], [PICK], live=False, effort="low")
        for name, a in calls:
            r = next((r for r in made if r["hand"] in str(a.get("best", "")).lower() or NAMES[r["hand"]].lower() in str(a.get("best", "")).lower()), None)
            if r:
                return r, str(a.get("why") or "it fits the job best")[:300]
        return min(made, key=lambda r: r["size"]), "it is the smallest change."

    def one_answer(self, good):
        """No files changed: five answers to a question become one."""
        if len(good) == 1:
            return good[0]["text"]
        rows = "\n\n".join(f"{NAMES[r['hand']]}: {saver.cap(r['text'], 1200)}" for r in good)
        text, _ = self.think("Several agents answered the owner's question. Write one clear answer from them. Where they disagree, say so and say what is more likely. Do not mention that you merged anything unless they disagree.",
                             self.talk() + [{"role": "user", "text": self.text + "\n\nTHE ANSWERS\n" + rows}])
        self.c.note("All at once answered: " + text[:240])
        return text

    def parts(self, team):
        """Every harness makes its own part at the same moment, then Arin joins the parts."""
        notes = space.notes(self.project, self.text, 9000)
        plan = "\n".join(f"- {NAMES[h]}: {H.GOOD_AT.get(h, 'small jobs')}" for h in team)
        _, calls = self.think("Divide the owner's job into separate parts that can be made at the same moment, at most one for each agent, each touching different files where possible. Call split. Each part: a clear and complete job in your own words, so that no requirement gets lost between the parts, "
                              f"with the exact names other parts will rely on. Fewer parts are fine.\n\nAGENTS\n{plan}\n\nPROJECT\n{notes[:5000]}", self.talk() + [{"role": "user", "text": self.text}], [SPLIT], live=False)
        ps = [p for name, a in calls if name == "split" for p in a.get("parts") or [] if isinstance(p, dict) and p.get("job")]
        if len(ps) < 2:
            self.c.emit({"t": "note", "d": "This job has no separate parts, so one harness does it."})
            return self.closing(self.careful(ps[0] if ps else {"to": NAMES[team[0]], "job": self.text}, self.members(), True))
        ms, free = self.members(), list(team)
        given = []
        for p in ps[:len(team)]:
            h = self.find(ms, p.get("to"))["hand"]
            h = h if h in free else free[0]
            free.remove(h)
            given.append((h, p["job"]))
        self.c.emit({"t": "all", "hands": [h for h, _ in given], "share": "split", "saver": "shared"})
        self.c.emit({"t": "plan", "jobs": [{"to": NAMES[h], "job": j[:300]} for h, j in given]})
        gate, res = saver.Gate(), {}
        whole = "The whole job is divided. Other agents make the other parts right now, so make only yours:\n" + "\n".join(f"{NAMES[h]}: {j[:200]}" for h, j in given)
        mode = self.r["saver"] if self.r.get("saver") in saver.WHOLE else "shared"

        def one(h, j, d):
            try:
                r = self.job(h, j, cwd=d, mode=mode, gate=gate if mode == "shared" else None, notes=notes + "\n\n" + whole, effort=self.r.get("effort"))
                r["at"] = self.sp.keep(h)
                res[h] = r
            except (Stopped, wire.ApiError, RuntimeError, OSError) as x:
                res[h] = {"ok": False, "text": str(x), "hand": h, "who": NAMES[h], "n": 0}

        ts = [threading.Thread(target=one, args=(h, j, self.sp.copy(h, self.base)), daemon=True) for h, j in given]
        for t in ts:
            t.start()
        while any(t.is_alive() for t in ts):
            time.sleep(0.1)
            self.check()
        late = [(h, j) for h, j in given if not res.get(h, {}).get("ok")]
        ok = [res[h] for h, _ in given if res.get(h, {}).get("ok")]

        def settle(folder, files):
            self.c.emit({"t": "note", "d": "Two parts changed the same lines in " + ", ".join(files) + ". Settling it."})
            self.job("arin", "Two parts of one job changed the same lines. Settle every <<<<<<< ======= >>>>>>> place in " + ", ".join(files) + " so that both parts work. Leave no markers.", cwd=folder, notes=space.notes(folder, " ".join(files), 8000), quiet=True)

        done, clash = self.sp.join(self.base, [r["at"] for r in ok], settle) if ok else ([], [])
        self.c.emit({"t": "applied", "hand": "", "files": done, "clash": clash})
        for h, j in late:  # a part that failed is made by the next one, now in the joined project
            self.c.emit({"t": "note", "d": f"{NAMES[h]} did not finish its part. Another one makes it."})
            res[h] = self.careful({"to": NAMES[next((x for x in team if x != h), h)], "job": j}, ms)
        t = self.tests(self.project, 0)
        if t and not t["pass"]:
            self.careful({"to": NAMES[team[0]], "job": "The parts of this project were just joined and its own tests fail. Find out why and fix it.\n" + saver.cap(t["out"], 1500)}, ms)
        self.clean(team)
        for h, j in given:
            self.c.note(f"{NAMES[h]} made a part: {j[:120]} -> {saver.did(res[h]['text'])[:160]}")
        facts = "\n".join(f"{NAMES[h]}: {saver.cap(res[h]['text'], 500)}" for h, _ in given)
        text, _ = self.think("The team finished a divided job. Tell the owner what was made and how the parts fit. Use only these results.\n" + saver.SUMMARY, [{"role": "user", "text": "THE JOB\n" + self.text[:800] + "\n\nRESULTS\n" + facts + (f"\nClashes settled in: {', '.join(clash)}" if clash else "")}])
        return text

    # ---------------------------------------------------------------- design review

    def review(self):
        """Several critics look at a plan, each from one side, before any code is written. Then the plan is made better."""
        sides = [("Codex", "what will break, and which cases are forgotten"), ("Claude Code", "what is too complicated, and what a simpler plan looks like"), ("Antigravity", "what the person using it will find confusing or slow")][:int(self.r.get("critics") or 3)]
        self.c.emit({"t": "all", "hands": [], "share": "review", "saver": "shared"})
        plan, out = self.text, []
        files = space.notes(self.project, plan, 4000)
        base = "You are a strict but fair reviewer. A plan follows. Nothing is built yet. Name only real problems, at most five, each in one sentence with what to do instead.\n\nPROJECT\n" + files
        for i, (n, side) in enumerate(sides):
            self.n += 1
            self.c.emit({"t": "lane", "n": self.n, "hand": "arin", "who": n + "'s view", "state": "working", "note": "Reading the plan"})
            text, _ = self.think(base, [{"role": "user", "text": "THE PLAN\n" + plan + f"\n\nLook only at: {side}."}], live=False)
            out.append(f"{side}:\n{text}")
            self.c.emit({"t": "lane", "n": self.n, "hand": "arin", "who": n + "'s view", "state": "done", "note": saver.first_sentence(text, 160), "text": text})
        text, _ = self.think("Make the plan better with these reviews. Take what is right, leave what is not. Answer with: the better plan, short and in steps, then one line on what you changed and why. End with **Summary — what I did:** and **What to do next:**, one or two plain sentences each.", [{"role": "user", "text": "THE PLAN\n" + plan + "\n\nREVIEWS\n" + "\n\n".join(out)}])
        self.c.note("The plan was reviewed: " + text[:300])
        return text
