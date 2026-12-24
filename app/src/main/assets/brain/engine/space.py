"""
Arin Brain, part 3: the project.

- Undo points: before every message a hidden copy of the project is kept, outside the project, so nothing of it shows there.
- Copies: harnesses that work at the same moment each get their own copy, so they can't break each other's work.
- Joining: the winner's change, or every harness's part, goes back into the real project. A clash is found, never hidden.
- Project notes: what the project looks like and the files that matter for this job, worked out on the phone without any AI.
- Quick tests: run on the phone, without any AI. Apps are never built here.
"""
import json
import os
import re
import shutil
import subprocess

HEAVY = {".git", "node_modules", "build", "dist", "out", "target", ".gradle", ".idea", "__pycache__", ".venv", "venv", "vendor", ".next", ".cache", "Pods", ".dart_tool", "coverage"}
SHARE = ("node_modules", ".venv", "venv", "vendor")  # installed packages: the copies use the project's own, they are not copied
CODE = {".py", ".js", ".jsx", ".ts", ".tsx", ".kt", ".kts", ".java", ".c", ".h", ".cpp", ".hpp", ".cc", ".go", ".rs", ".rb", ".php", ".swift", ".dart", ".cs", ".lua", ".sh", ".sql",
        ".html", ".css", ".scss", ".vue", ".svelte", ".xml", ".json", ".yml", ".yaml", ".toml", ".md", ".txt", ".gradle", ".properties", ".gd", ".ini", ".cfg"}


def sh(cmd, cwd=None, timeout=120, env=None):
    try:
        p = subprocess.run(["bash", "-c", cmd], cwd=cwd, capture_output=True, text=True, errors="replace", timeout=timeout, stdin=subprocess.DEVNULL, env=env)
        return p.returncode, (p.stdout + p.stderr).strip()
    except subprocess.TimeoutExpired as e:
        return 124, ((e.stdout or b"").decode("utf8", "replace") if isinstance(e.stdout, bytes) else (e.stdout or "")) + "\n(stopped: it took too long)"


class Space:
    """The hidden history of one chat's project."""
    def __init__(self, project, home):
        self.project, self.git_dir, self.copies = os.path.realpath(project), os.path.join(home, "undo.git"), os.path.join(home, "copies")
        self.env = {**os.environ, "GIT_AUTHOR_NAME": "Arin", "GIT_AUTHOR_EMAIL": "arin@phone", "GIT_COMMITTER_NAME": "Arin", "GIT_COMMITTER_EMAIL": "arin@phone",
                    "GIT_CONFIG_NOSYSTEM": "1", "HOME": home, "GIT_CONFIG_GLOBAL": "/dev/null"}
        os.makedirs(self.copies, exist_ok=True)
        if not os.path.isdir(self.git_dir):
            subprocess.run(["git", "init", "-q", "--bare", "-b", "main", self.git_dir], env=self.env, capture_output=True)
            for k, v in (("core.bare", "false"), ("core.quotepath", "false"), ("gc.auto", "0"), ("core.autocrlf", "false"), ("core.fileMode", "false")):
                subprocess.run(["git", "--git-dir", self.git_dir, "config", k, v], env=self.env, capture_output=True)
            os.makedirs(os.path.join(self.git_dir, "info"), exist_ok=True)
            with open(os.path.join(self.git_dir, "info", "exclude"), "w") as f:
                f.write("\n".join(f"{x}" for x in sorted(HEAVY)) + "\n*.apk\n*.aab\n*.mp4\n*.zip\n")

    def git(self, *a, cwd=None, ok=False, timeout=300):
        """Runs git on the hidden history; `cwd` = one of the copies."""
        base = ["git"] if cwd else ["git", "--git-dir", self.git_dir, "--work-tree", self.project]
        p = subprocess.run(base + list(a), cwd=cwd or self.project, env=self.env, capture_output=True, text=True, errors="replace", timeout=timeout, stdin=subprocess.DEVNULL)
        if p.returncode and not ok:
            raise RuntimeError(f"git {a[0]}: {(p.stderr or p.stdout).strip()[:300]}")
        return p.stdout.strip() if not ok else p

    # ---- undo points

    def point(self, name):
        """Keeps the project as it is now. Returns the point's id."""
        self.git("add", "-A", "--", ".")
        has = self.git("rev-parse", "-q", "--verify", "HEAD", ok=True)
        if has.returncode == 0 and self.git("diff", "--cached", "--quiet", ok=True).returncode == 0:
            return has.stdout.strip()
        self.git("commit", "-q", "--allow-empty", "-m", (name or "point")[:200])
        return self.git("rev-parse", "HEAD")

    def points(self, n=60):
        p = self.git("log", f"-{n}", "--format=%H%x09%ct%x09%s", ok=True)
        rows = [r.split("\t", 2) for r in p.stdout.splitlines()] if p.returncode == 0 else []
        return [{"id": a, "time": int(b), "name": c} for a, b, c in rows]

    def changed(self, a, b=None, cwd=None):
        """Files that differ between two points (or a point and now)."""
        out = self.git("diff", "--name-status", "--no-renames", *self._to(a, b, cwd), cwd=cwd)
        return [tuple(x.split("\t", 1)) for x in out.splitlines() if "\t" in x]

    def diff(self, a, b=None, limit=200_000):
        return self.git("diff", "--no-color", "--no-renames", *self._to(a, b))[:limit]

    def _to(self, a, b, cwd=None):
        """Point a against point b, or against the project as it is now, new files included."""
        if b:
            return [a, b]
        self.git("add", "-A", "--", ".", cwd=cwd)
        return ["--cached", a]

    def back(self, to):
        """Puts the project back as it was at a point (after keeping the present state, so this can be undone too)."""
        now = self.point("before going back")
        return self._bring(now, to)

    def _bring(self, now, to):
        """Changes only the files that differ, in the real project."""
        files = self.changed(now, to)
        for st, f in files:
            p = os.path.join(self.project, f)
            if st == "D":
                if os.path.lexists(p):
                    os.remove(p)
                d = os.path.dirname(p)
                while d != self.project and d.startswith(self.project) and os.path.isdir(d) and not os.listdir(d):
                    os.rmdir(d)
                    d = os.path.dirname(d)
        have = [f for st, f in files if st != "D"]
        for i in range(0, len(have), 200):
            self.git("checkout", to, "--", *have[i:i + 200])
        self.git("add", "-A", "--", ".")
        self.git("commit", "-q", "--allow-empty", "-m", "applied")
        return [f for _, f in files]

    # ---- copies

    def copy(self, name, point):
        d = os.path.join(self.copies, name)
        self.drop(name)
        self.git("worktree", "add", "-q", "--force", "-B", "try/" + name, d, point)
        for s in SHARE:
            src = os.path.join(self.project, s)
            if os.path.isdir(src) and not os.path.lexists(os.path.join(d, s)):
                os.symlink(src, os.path.join(d, s))
        return d

    def keep(self, name):
        """Notes what a copy looks like now. Returns (its point, number of files changed since the start)."""
        d = os.path.join(self.copies, name)
        self.git("add", "-A", "--", ".", cwd=d)
        self.git("commit", "-q", "--allow-empty", "-m", "try", cwd=d)
        return self.git("rev-parse", "HEAD", cwd=d)

    def drop(self, name):
        d = os.path.join(self.copies, name)
        if os.path.isdir(d):
            for s in SHARE:  # only the link goes, never the packages behind it
                p = os.path.join(d, s)
                if os.path.islink(p):
                    os.unlink(p)
            self.git("worktree", "remove", "--force", d, ok=True)
            shutil.rmtree(d, ignore_errors=True)
        self.git("worktree", "prune", ok=True)

    def join(self, base, tries, settle=None):
        """
        Brings one or more finished tries into the real project, on top of whatever changed there meanwhile.
        settle(folder, files) is called when two changed the same lines. Returns (files changed, files that clashed).
        """
        now = self.point("before the change")
        if len(tries) == 1 and self.git("diff", "--quiet", base, now, ok=True).returncode == 0:
            return self._bring(now, tries[0]), []
        d, clashed = self.copy("join", now), []
        for t in tries:
            m = self.git("merge", "-q", "--no-edit", "-m", "part", t, cwd=d, ok=True)
            if m.returncode:
                files = self.git("diff", "--name-only", "--diff-filter=U", cwd=d).splitlines()
                clashed += files
                if settle and files:
                    settle(d, files)
                left = [f for f in files if os.path.exists(os.path.join(d, f)) and "<<<<<<< " in open(os.path.join(d, f), errors="replace").read()]
                for f in left:  # still not settled: keep both sides, the later one after the earlier one, and say so
                    p = os.path.join(d, f)
                    text = re.sub(r"^(<<<<<<< .*|=======|>>>>>>> .*)\n", "", open(p, errors="replace").read(), flags=re.M)
                    open(p, "w").write(text)
                self.git("add", "-A", "--", ".", cwd=d)
                self.git("commit", "-q", "--allow-empty", "-m", "settled", cwd=d)
        end = self.git("rev-parse", "HEAD", cwd=d)
        done = self._bring(now, end)
        self.drop("join")
        return done, clashed


# ------------------------------------------------------------------ project notes, without any AI

SYMBOL = re.compile(r"^\s*(?:export\s+|public\s+|private\s+|internal\s+|protected\s+|static\s+|async\s+|suspend\s+|override\s+|abstract\s+|open\s+|data\s+|sealed\s+|default\s+|@\w+\s+)*"
                    r"(?:(?:class|interface|object|enum|struct|trait|def|fun|func|function|fn|impl|type|module)\s+([A-Za-z_][\w.]*)|(?:const|let|var)\s+([A-Za-z_]\w*)\s*=\s*(?:async\s*)?(?:\(|function))", re.M)
STOP = set("the a an and or of to in on for with is are was be it this that make fix add new my your please when then find out why what how from into all any app code file files should must need want does not can you i we me do done test run".split())


def walk(root, most=4000):
    out = []
    for d, dirs, files in os.walk(root):
        dirs[:] = sorted(x for x in dirs if x not in HEAVY and not x.startswith(".git"))
        for f in sorted(files):
            p = os.path.relpath(os.path.join(d, f), root)
            out.append(p)
            if len(out) >= most:
                return out
    return out


def _read(root, p, most=200_000):
    try:
        with open(os.path.join(root, p), "rb") as f:
            b = f.read(most)
        return None if b"\0" in b[:2000] else b.decode("utf8", "replace")
    except OSError:
        return None


def notes(root, text, budget=12_000):
    """The project in short: its files, and the ones that matter for this job in full (or the part around the match)."""
    files = walk(root)
    if not files:
        return "The project folder is empty."
    words = {w.lower() for w in re.findall(r"[^\W_]{3,}", re.sub(r"([a-z])([A-Z])", r"\1 \2", text)) if w.lower() not in STOP}
    ids = set(re.findall(r"[A-Za-z_][\w]*(?:\.[A-Za-z]\w*)+|[a-z]+[A-Z]\w+|\w+_\w+", text))
    named = [f for f in files if f in text or (os.path.basename(f) in text and len(os.path.basename(f)) > 3)]
    score, body = {}, {}
    for f in files:
        ext = os.path.splitext(f)[1].lower()
        if ext not in CODE and os.path.basename(f) not in ("Makefile", "Dockerfile"):
            continue
        t = _read(root, f)
        if t is None:
            continue
        body[f] = t
        low, name = t.lower(), f.lower()
        s = 40 if f in named else 0
        s += sum(6 for w in words if w in name) + sum(min(low.count(w), 4) for w in words) + sum(5 for i in ids if i in t)
        if re.search(r"(^|/)(main|index|app|mainactivity)\.\w+$", name):
            s += 2
        if ext in (".md", ".json", ".lock", ".txt") and f not in named:
            s *= 0.3
        score[f] = s
    listed = files if len(files) <= 120 else sorted(sorted(files, key=lambda f: (-score.get(f, 0), f))[:120])
    lines = []
    for f in listed:
        t = body.get(f)
        sym = [a or b for a, b in SYMBOL.findall(t)][:8] if t and os.path.splitext(f)[1] not in (".md", ".json", ".txt", ".html", ".css", ".xml") else []
        lines.append(f"{f} ({t.count(chr(10)) + 1} lines)" + (": " + ", ".join(sym) if sym and len(files) <= 60 else "") if t is not None else f)
    out = [f"FILES ({len(files)}" + (", the most fitting 120 shown" if len(files) > 120 else "") + ")", "\n".join(lines)]
    left = budget - len(out[1])
    for f in sorted((f for f in body if score[f] > 0), key=lambda f: (-score[f], len(body[f]))):
        t = body[f]
        if left < 300:
            break
        if len(t) <= min(left, 7000):
            out.append(f"--- {f}\n{t.rstrip()}")
            left -= len(t) + len(f) + 8
            continue
        part = _around(t, words | {i.lower() for i in ids}, min(left, 3000))
        if part:
            out.append(f"--- {f} (parts)\n{part}")
            left -= len(part) + len(f) + 16
    return "\n".join(out)


def _around(t, words, most):
    """The places in a long file that fit the job, with their line numbers."""
    rows, keep = t.split("\n"), set()
    for i, r in enumerate(rows):
        if any(w in r.lower() for w in words):
            keep.update(range(max(0, i - 4), min(len(rows), i + 9)))
    out, last, size = [], None, 0
    for i in sorted(keep):
        if last is not None and i != last + 1:
            out.append("…")
        line = f"{i + 1}: {rows[i][:240]}"
        size += len(line) + 1
        if size > most:
            break
        out.append(line)
        last = i
    return "\n".join(out)


# ------------------------------------------------------------------ quick tests, without any AI

def test_command(root):
    """The project's own quick test, or None. Building an app is never a quick test."""
    def has(*n):
        return any(os.path.exists(os.path.join(root, x)) for x in n)
    if has("arin-test.sh"):
        return "bash arin-test.sh"
    if has("package.json"):
        try:
            s = (json.load(open(os.path.join(root, "package.json"))).get("scripts") or {}).get("test", "")
        except (ValueError, OSError):
            s = ""
        if s and "no test specified" not in s:
            return "CI=1 npm test --silent"
    files = walk(root, 1500)
    if any(re.search(r"(^|/)(test_[^/]*|[^/]*_test)\.py$", f) for f in files):
        return "if python3 -c 'import pytest' 2>/dev/null; then python3 -m pytest -q; else python3 -m unittest -q; fi"
    if has("go.mod") and any(f.endswith("_test.go") for f in files):
        return "go test ./..."
    if has("Cargo.toml"):
        return "cargo test -q"
    if has("Makefile") and re.search(r"^test:", open(os.path.join(root, "Makefile"), errors="replace").read(), re.M):
        return "make test"
    return None


def quick_tests(root, timeout=180):
    """Runs them. Returns None when there are none, else {"ok", "all", "pass", "out"}."""
    cmd = test_command(root)
    if not cmd:
        return None
    code, out = sh(cmd, root, timeout, {**os.environ, "PYTHONDONTWRITEBYTECODE": "1"})
    total = bad = None
    m = re.search(r"^Ran (\d+) tests?", out, re.M)
    if m:
        total, bad = int(m[1]), sum(int(x) for x in re.findall(r"(?:failures|errors)=(\d+)", out))
    else:
        p, f = re.findall(r"(\d+) (?:passed|passing)", out), re.findall(r"(\d+) (?:failed|failing|errors?)\b", out)
        t = re.search(r"^# tests (\d+)[\s\S]*?^# fail (\d+)", out, re.M)
        if t:
            total, bad = int(t[1]), int(t[2])
        elif p or f:
            bad = int(f[-1]) if f else 0
            total = (int(p[-1]) if p else 0) + bad
    if total is None:
        total, bad = 1, 0 if code == 0 else 1
    if code and not bad:
        bad = max(1, total - 0 if total == 1 else 1)
    return {"ok": max(0, total - bad), "all": total, "pass": code == 0, "out": out[-3000:], "cmd": "python tests" if "unittest" in cmd else cmd.replace("CI=1 ", "").replace(" --silent", "")}
