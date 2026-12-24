"""
Arin Brain, part 6: terminals and running commands for the Terminal and Run pages.
A terminal is a real one (a pty), so full-screen programs such as nano, vim and htop work in it.
"""
import fcntl
import os
import pty
import re
import signal
import struct
import subprocess
import termios
import threading
import time
import uuid

import hands

KEEP = 400_000  # how much of a terminal's past is kept


class Term:
    def __init__(self, cmd, cwd, cols, rows, env, name=""):
        self.id, self.name, self.cwd, self.cmd = uuid.uuid4().hex[:8], name or "Terminal", cwd, cmd
        self.buf, self.start, self.cv, self.code = b"", 0, threading.Condition(), None
        master, slave = pty.openpty()
        self.fd = master
        self.size(cols, rows)
        argv = ["bash", "-lc", cmd] if cmd else ["bash", "-l"]
        try:  # Ubuntu's own start file asks for the names of Android's groups, which have none, and says so at every start
            open(os.path.join(env.get("HOME") or "/root", ".hushlogin"), "a").close()
        except OSError:
            pass

        def mine():
            os.setsid()
            fcntl.ioctl(0, termios.TIOCSCTTY, 0)

        self.p = subprocess.Popen(argv, cwd=cwd if os.path.isdir(cwd) else "/root", env={**env, "TERM": "xterm-256color", "COLORTERM": "truecolor", "CI": ""}, stdin=slave, stdout=slave, stderr=slave, preexec_fn=mine)
        os.close(slave)
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        while True:
            try:
                b = os.read(self.fd, 65536)
            except OSError:
                b = b""
            if not b:
                break
            with self.cv:
                self.buf += b
                if len(self.buf) > KEEP:
                    cut = len(self.buf) - KEEP
                    self.buf, self.start = self.buf[cut:], self.start + cut
                self.cv.notify_all()
        self.code = self.p.wait()
        with self.cv:
            self.cv.notify_all()

    def read(self, at, wait):
        """New bytes since position `at`; waits up to `wait` seconds for some."""
        end = time.time() + wait
        with self.cv:
            while self.start + len(self.buf) <= at and self.code is None and time.time() < end:
                self.cv.wait(max(0.02, end - time.time()))
            at = max(at, self.start)
            b = self.buf[at - self.start:][:200_000]
            return b, at + len(b)

    def write(self, b):
        while b:
            b = b[os.write(self.fd, b):]

    def size(self, cols, rows):
        fcntl.ioctl(self.fd, termios.TIOCSWINSZ, struct.pack("HHHH", max(2, rows), max(2, cols), 0, 0))

    def close(self):
        hands.end(self.p)
        try:
            os.close(self.fd)
        except OSError:
            pass


class Job:
    """One command from the Run page, with its live output."""
    def __init__(self, cmd, cwd, env, name=""):
        self.id, self.cmd, self.cwd, self.name, self.t0, self.secs, self.code = uuid.uuid4().hex[:8], cmd, cwd, name or cmd[:60], time.time(), None, None
        self.out, self.cut, self.cv = "", 0, threading.Condition()
        self.p = subprocess.Popen(["bash", "-lc", cmd], cwd=cwd if os.path.isdir(cwd) else "/root", env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True)
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        while True:
            b = self.p.stdout.read1(65536)
            if not b:
                break
            with self.cv:
                self.out += re.sub(r"\x1b\[[0-9;?]*[ -/]*[@-~]", "", b.decode("utf8", "replace"))
                if len(self.out) > KEEP:
                    n = len(self.out) - KEEP
                    self.out, self.cut = self.out[n:], self.cut + n
                self.cv.notify_all()
        code = self.p.wait()
        with self.cv:
            self.code, self.secs = code, round(time.time() - self.t0, 1)
            self.cv.notify_all()

    def read(self, at, wait):
        end = time.time() + wait
        with self.cv:
            while self.cut + len(self.out) <= at and self.code is None and time.time() < end:
                self.cv.wait(max(0.02, end - time.time()))
            at = max(at, self.cut)
            s = self.out[at - self.cut:]
            return s, at + len(s)

    def row(self):
        return {"id": self.id, "cmd": self.cmd, "cwd": self.cwd, "name": self.name, "code": self.code, "secs": self.secs or round(time.time() - self.t0, 1), "running": self.code is None}

    def stop(self):
        hands.end(self.p)


class Host:
    def __init__(self, env):
        self.env, self.terms, self.jobs = env, {}, {}

    def open(self, cmd, cwd, cols, rows, name):
        t = Term(cmd, cwd, cols, rows, self.env(cwd), name)
        self.terms[t.id] = t
        return t

    def run(self, cmd, cwd, name):
        j = Job(cmd, cwd, self.env(cwd), name)
        self.jobs[j.id] = j
        old = [k for k, v in list(self.jobs.items()) if v.code is not None][:-30]
        for k in old:
            del self.jobs[k]
        return j

    def close_all(self):
        for x in list(self.terms.values()):
            x.close()
        for x in list(self.jobs.values()):
            x.stop()


def _rx(pat, case):
    try:
        return re.compile(pat, 0 if case else re.I)
    except re.error as x:
        raise ValueError(f"This search pattern is not complete: {x}")


def find(root, text, regex=False, case=False, word=False, most=600):
    """Every place in the project's files where the text is."""
    import space
    pat = text if regex else re.escape(text)
    if word:
        pat = rf"\b(?:{pat})\b"
    rx = _rx(pat, case)
    hits, files = [], 0
    for f in space.walk(root, 20000):
        t = space._read(root, f, 2_000_000)
        if t is None:
            continue
        n = 0
        for i, row in enumerate(t.split("\n")):
            for m in rx.finditer(row):
                if m.end() == m.start():
                    continue
                n += 1
                if len(hits) < most:
                    a = max(0, m.start() - 60)
                    hits.append({"file": f, "line": i + 1, "col": m.start() + 1, "text": row[a:a + 220], "at": m.start() - a, "len": m.end() - m.start()})
        files += n > 0
    return {"hits": hits, "files": files, "more": len(hits) >= most}


def replace(root, text, new, regex=False, case=False, word=False, only=None):
    """Replaces it in the chosen files. Returns how many places changed in which file."""
    import space
    pat = text if regex else re.escape(text)
    if word:
        pat = rf"\b(?:{pat})\b"
    rx, done = _rx(pat, case), {}
    for f in only or space.walk(root, 20000):
        t = space._read(root, f, 5_000_000)
        if t is None:
            continue
        out, n = rx.subn(new if regex else lambda m: new, t)
        if n:
            with open(os.path.join(root, f), "w", errors="surrogateescape") as o:
                o.write(out)
            done[f] = n
    return done
