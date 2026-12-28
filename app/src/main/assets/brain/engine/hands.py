"""
Arin Brain, part 4: the five harnesses. How each one is installed, set up and started, on the owner's API or on a login.

The programs are the makers' own (Claude Code by Anthropic, Codex by OpenAI, OpenCode by SST, DeepSeek Harness by DeepSeek,
Antigravity by Google) and are downloaded from the makers when the owner installs them. None of them is part of Arin.
On the owner's API a harness gets Arin's own address on this phone and a throwaway key, so it never sees the real one.
"""
import base64
import hashlib
import json
import os
import platform
import re
import shutil
import signal
import subprocess
import tarfile
import threading
import time
import urllib.request

import saver

ORDER = ["claude", "codex", "opencode", "dsh", "agy"]
NAMES = {"claude": "Claude Code", "codex": "Codex", "opencode": "OpenCode", "dsh": "DeepSeek Harness", "agy": "Antigravity"}
TESTED = {"claude": "2.1.357", "codex": "0.180.0", "opencode": "1.19.6", "dsh": "0.3.0-rc.4", "agy": ""}  # the versions this engine was tested with
SIZES = {"claude": "about 340 MB", "codex": "about 390 MB", "opencode": "about 210 MB", "dsh": "about 860 MB", "agy": "about 360 MB"}
GOOD_AT = {"claude": "big builds over many files", "codex": "precise fixes, finding causes, checking work", "opencode": "quick, simple changes",
           "dsh": "tests and odd cases, the cheapest", "agy": "screens, design and web pages"}
LOGIN = {"claude": "Claude login", "codex": "ChatGPT login", "opencode": "OpenCode's own models", "dsh": "", "agy": "Google login"}
ARCH = "arm64" if platform.machine() in ("aarch64", "arm64") else "x64"
REGISTRY = "https://registry.npmjs.org/"


class Hands:
    def __init__(self, base, port):
        self.base, self.port, self.bin = base, port, os.path.join(base, "bin")
        os.makedirs(self.bin, exist_ok=True)

    # ---------------------------------------------------------------- installed?

    def path(self, h):
        """Where the program is, or None. A program the owner already had in Linux counts too."""
        own = {"claude": "claude/claude", "codex": "codex/bin/codex", "opencode": "opencode/opencode", "dsh": "dsh/node_modules/.bin/dsh", "agy": "agy/agy"}[h]
        p = os.path.join(self.bin, own)
        if os.path.exists(p):
            return p
        more = {"claude": ["/usr/local/lib/arin-claude/claude"], "codex": [], "opencode": [], "dsh": [], "agy": ["/root/.local/bin/agy"]}[h]
        for q in more + [os.environ.get("ARIN_TEST_" + h.upper(), "")]:
            if q and os.path.exists(q) and not os.path.islink(q) or (q and os.environ.get("ARIN_TEST_" + h.upper()) == q):
                return q
        found = shutil.which(h)
        return found if found and h != "claude" else None  # Arin's own `claude` command is a starter with other settings: not used here

    def version(self, h):
        p = self.path(h)
        if not p:
            return None
        note = os.path.join(self.bin, h + ".version")
        try:
            if os.path.exists(note) and os.path.getmtime(note) >= os.path.getmtime(p):
                return open(note).read().strip()
            out = subprocess.run([p, "--version"], capture_output=True, text=True, timeout=60, stdin=subprocess.DEVNULL, env={**os.environ, "HOME": self.base}).stdout
            v = (re.search(r"\d+\.\d+[\w.\-]*", out) or [""])[0]
            with open(note, "w") as f:
                f.write(v)
            return v
        except (OSError, subprocess.SubprocessError):
            return ""

    def list(self):
        return [{"id": h, "name": NAMES[h], "installed": bool(self.path(h)), "version": self.version(h) if self.path(h) else None, "tested": TESTED[h], "size": SIZES[h],
                 "good": GOOD_AT[h], "login": LOGIN[h], "loggedIn": self.logged_in(h)} for h in ORDER]

    def logged_in(self, h):
        f = {"claude": ["/root/.cc_token"], "codex": ["/root/.codex/auth.json"], "opencode": [], "dsh": [], "agy": ["/root/.gemini/oauth_creds.json", "/root/.gemini/antigravity-cli/credentials.json"]}[h]
        return any(os.path.exists(x) and os.path.getsize(x) > 20 for x in f) or h == "opencode"

    # ---------------------------------------------------------------- installing

    def install(self, h, log, newest=False):
        """Downloads one harness from its maker. A dropped connection goes on where it stopped."""
        d = os.path.join(self.bin, h)
        v = "latest" if newest or not TESTED[h] else TESTED[h]
        if h == "claude":
            self._npm(f"@anthropic-ai/claude-code-linux-{ARCH}", v, {"package/claude": "claude"}, d, log)
        elif h == "codex":
            if v == "latest":
                v = self._meta("@openai/codex", "latest")["version"]
            self._npm("@openai/codex", f"{v}-linux-{ARCH}", None, d, log, keep=lambda n: "/voice/" not in n, strip="vendor/*/")
        elif h == "opencode":
            self._npm(f"opencode-linux-{ARCH}", v, {"package/bin/opencode": "opencode"}, d, log)
        elif h == "dsh":
            node = self._node(log)
            log("Installing DeepSeek Harness with npm (about 670 small packages, this one takes longest)…")
            os.makedirs(d, exist_ok=True)
            env = {**os.environ, "NODE_OPTIONS": "--max-old-space-size=3072", "MALLOC_TOP_PAD_": "268435456", "PATH": os.path.dirname(node) + ":" + os.environ.get("PATH", "")}
            n, why = 0, []
            for turn in range(6):  # npm keeps what it has fetched, so after a dropped connection or a crash it goes on where it was
                p = subprocess.Popen(["npm", "install", "--prefix", d, "--no-audit", "--no-fund", "--fetch-retries", "6", "--loglevel", "http", f"@deepseek-ai/dsh@{v}"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace", env=env, stdin=subprocess.DEVNULL)
                why = []
                for line in p.stdout:
                    n += "fetch" in line
                    if re.search(r"double free|corruption|malloc\(\)|Segmentation fault|Aborted", line):
                        why.append("npm crashed, which happens now and then in Linux on a phone")
                        continue
                    if re.match(r"npm (error|ERR!)", line):
                        why.append(re.sub(r"^npm (error|ERR!)\s*", "", line.strip())[:160])
                    elif n and n % 60 == 0 or not re.search("fetch|npm http", line):
                        log(f"{n} files fetched" if "fetch" in line else line.strip()[:200])
                if not p.wait():
                    break
                log("npm stopped (" + (why[0] if why else "no reason given") + "). Going on where it was…")
                time.sleep(1 if why and "crashed" in why[0] else 3 + 5 * turn)
            else:
                raise RuntimeError("npm could not install it: " + ("; ".join(w for w in why if w)[:300] or "no reason given") + ". Look at the free storage, or try again on Wi-Fi.")
        elif h == "agy":
            os.makedirs(d, exist_ok=True)
            log("Running Google's own installer…")
            for turn in range(3):
                p = subprocess.run(["bash", "-c", f"curl -fsSL --retry 5 https://antigravity.google/cli/install.sh -o '{d}/install.sh' && bash '{d}/install.sh' --dir '{d}'"], capture_output=True, text=True, timeout=3000, stdin=subprocess.DEVNULL)
                if os.path.exists(os.path.join(d, "agy")) or os.path.exists("/root/.local/bin/agy"):
                    break
                log("Google's installer stopped. Once more…")
                time.sleep(3 + 5 * turn)
            if not os.path.exists(os.path.join(d, "agy")):
                got = "/root/.local/bin/agy"
                if not os.path.exists(got):
                    raise RuntimeError((p.stdout + p.stderr).strip()[-300:] or "Google's installer did not finish")
                shutil.move(got, os.path.join(d, "agy"))
        note = os.path.join(self.bin, h + ".version")
        if os.path.exists(note):
            os.remove(note)
        got = self.version(h)
        if got is None:
            raise RuntimeError("The download finished, but the program is not there")
        log(f"{NAMES[h]} {got} is ready")

    def remove(self, h):
        d = os.path.join(self.bin, h)
        if os.path.isdir(d):
            shutil.rmtree(d)

    def _meta(self, pkg, v):
        for turn in range(4):
            try:
                with urllib.request.urlopen(REGISTRY + pkg + "/" + v, timeout=60) as r:
                    return json.load(r)
            except (OSError, ValueError) as e:
                if turn == 3 or getattr(e, "code", 0) == 404:
                    raise
                time.sleep(2 + 3 * turn)

    def _npm(self, pkg, v, files, dest, log, keep=None, strip=None):
        meta = self._meta(pkg, v)
        url, want = meta["dist"]["tarball"], meta["dist"].get("integrity", "")
        tmp = os.path.join(self.bin, "dl-" + re.sub(r"\W+", "-", pkg + v) + ".tgz")
        log(f"Downloading {pkg} {meta['version']}")
        fetch(url, tmp, log)
        if want.startswith("sha512-"):
            s = hashlib.sha512()
            with open(tmp, "rb") as f:
                for b in iter(lambda: f.read(1 << 20), b""):
                    s.update(b)
            if base64.b64encode(s.digest()).decode() != want[7:]:
                os.remove(tmp)
                raise RuntimeError("The download was damaged. Tap Install again.")
        log("Unpacking…")
        new = dest + ".new"
        shutil.rmtree(new, ignore_errors=True)
        os.makedirs(new)
        with tarfile.open(tmp) as t:
            for m in t:
                if not m.isfile() or ".." in m.name:
                    continue
                if files is not None:
                    out = files.get(m.name)
                else:
                    out = re.sub("^package/" + (strip or "").replace("*", "[^/]+"), "", m.name) if not keep or keep(m.name) else None
                    if out and out.startswith("package/"):
                        out = None
                if out:
                    p = os.path.join(new, out)
                    os.makedirs(os.path.dirname(p), exist_ok=True)
                    with t.extractfile(m) as a, open(p, "wb") as b:
                        shutil.copyfileobj(a, b, 1 << 20)
                    os.chmod(p, 0o755)
        shutil.rmtree(dest, ignore_errors=True)
        os.rename(new, dest)
        os.remove(tmp)

    def _node(self, log):
        """DeepSeek Harness needs Node 24.22 or newer. The one in Linux is used if it fits, else a private one is fetched."""
        def fits(p):
            try:
                v = [int(x) for x in subprocess.run([p, "-v"], capture_output=True, text=True, timeout=30).stdout.strip().lstrip("v").split(".")[:2]]
                return v[0] > 24 or (v[0] == 24 and v[1] >= 22)
            except (OSError, ValueError, IndexError, subprocess.SubprocessError):
                return False
        mine = os.path.join(self.bin, "node", "bin", "node")
        for p in (mine, shutil.which("node")):
            if p and fits(p):
                return p
        log("Fetching Node.js 24 for it…")
        with urllib.request.urlopen("https://nodejs.org/dist/index.json", timeout=60) as r:
            v = next(x["version"] for x in json.load(r) if x["version"].startswith("v24."))
        tmp = os.path.join(self.bin, "node.tar.gz")
        fetch(f"https://nodejs.org/dist/{v}/node-{v}-linux-{ARCH}.tar.gz", tmp, log)
        d = os.path.join(self.bin, "node")
        shutil.rmtree(d, ignore_errors=True)
        os.makedirs(d)
        subprocess.run(["tar", "xzf", tmp, "-C", d, "--strip-components=1"], check=True)
        os.remove(tmp)
        return mine

    # ---------------------------------------------------------------- starting

    def start(self, h, job, line, home, cwd, login=False, model="", again=False, mode="shared", system="", mcp=None, effort=None):
        """
        Starts one job. Returns the running process. On the owner's API all traffic goes to `line` (saver.py) through
        http://127.0.0.1:<port>/h/<key>; on a login the harness talks to its maker itself.
        """
        exe = self.path(h)
        if not exe:
            raise RuntimeError(f"{NAMES[h]} is not installed yet")
        os.makedirs(home, exist_ok=True)
        base = f"http://127.0.0.1:{self.port}/h/{line.key}"
        env = self.env(line, home, cwd)
        argv = getattr(self, "_" + h)(exe, env, job, line, home, cwd, base, login, model, again, mode, system, mcp or {}, effort)
        out = open(os.path.join(line.dir, f"{line.n}-{h}.log"), "wb")
        talk = subprocess.DEVNULL
        if h == "opencode":  # it puts quotation marks into a job given on its command line, so the job goes in this way
            f = os.path.join(line.dir, f"{line.n}-job.txt")
            with open(f, "w") as o:
                o.write(job)
            talk = open(f)
        p = subprocess.Popen(argv, cwd=cwd, env=env, stdin=talk, stdout=out, stderr=subprocess.STDOUT, start_new_session=True)
        p.log, p.hand = out.name, h
        return p

    def env(self, line, home, cwd):
        """The surroundings of every harness and of Arin's own commands."""
        path = os.environ.get("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
        node = os.path.join(self.bin, "node", "bin")
        env = {"PATH": os.path.join(self.base, "cli") + ":" + (node + ":" if os.path.isdir(node) else "") + path, "LANG": "C.UTF-8", "TERM": "xterm-256color", "TMPDIR": "/tmp", "USER": "root",
               "PWD": cwd, "HOME": home, "NO_PROXY": "127.0.0.1,localhost", "no_proxy": "127.0.0.1,localhost", "IS_SANDBOX": "1", "CI": "1", "UV_USE_IO_URING": "0",
               "GLIBC_TUNABLES": "glibc.pthread.rseq=0", "ARIN_KEY": line.key, "GIT_TERMINAL_PROMPT": "0", "DEBIAN_FRONTEND": "noninteractive"}
        for k in ("GH_TOKEN", "GITHUB_TOKEN", "ANDROID_HOME", "ANDROID_SDK_ROOT", "JAVA_HOME", "SSL_CERT_FILE", "HTTPS_PROXY", "NODE_EXTRA_CA_CERTS"):
            if os.environ.get(k):
                env[k] = os.environ[k]
        return env

    def _claude(self, exe, env, job, line, home, cwd, base, login, model, again, mode, system, mcp, effort):
        os.makedirs(os.path.join(home, ".claude"), exist_ok=True)
        st = os.path.join(home, ".claude.json")
        if not os.path.exists(st):
            with open(st, "w") as f:
                json.dump({"hasCompletedOnboarding": True}, f)
        env.update(CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC="1", DISABLE_AUTOUPDATER="1", DISABLE_TELEMETRY="1", DISABLE_ERROR_REPORTING="1", CLAUDE_CODE_DISABLE_AUTO_MEMORY="1",
                   BASH_DEFAULT_TIMEOUT_MS="3600000", BASH_MAX_TIMEOUT_MS="3600000", ENABLE_TOOL_SEARCH="false")
        a = [exe, "-p", job, "--dangerously-skip-permissions", "--output-format", "stream-json", "--verbose", "--strict-mcp-config"]
        if mcp:
            f = os.path.join(home, "mcp.json")
            with open(f, "w") as o:
                json.dump({"mcpServers": mcp}, o)
            a += ["--mcp-config", f]
        if login:
            env["CLAUDE_CODE_OAUTH_TOKEN"] = open("/root/.cc_token").read().strip()
            a += ["--model", model or "sonnet"] + (["--effort", effort] if effort else [])
            if mode in saver.WHOLE:
                a += (["--append-system-prompt", system] if system else []) + (["--disallowedTools", ",".join(sorted(saver.UNFIT["claude"] - {"WebSearch"}))] if mode == "own" else [])
            else:  # Arin's short rules instead of the long built-in ones, and only the tools a job needs
                a += ["--system-prompt", system or " ", "--tools", "Bash,Read,Edit,Write,Glob,Grep,WebSearch,WebFetch", "--disable-slash-commands", "--setting-sources", ""]
        else:
            m = "arin"
            env.update(ANTHROPIC_BASE_URL=base, ANTHROPIC_AUTH_TOKEN=line.key, ANTHROPIC_MODEL=m, ANTHROPIC_SMALL_FAST_MODEL=m, ANTHROPIC_DEFAULT_OPUS_MODEL=m,
                       ANTHROPIC_DEFAULT_SONNET_MODEL=m, ANTHROPIC_DEFAULT_HAIKU_MODEL=m, CLAUDE_CODE_SUBAGENT_MODEL=m, CLAUDE_CODE_AUTO_COMPACT_WINDOW="170000")  # it writes its own summary of a long chat before a usual model is full
            if mode == "shared":
                a += ["--system-prompt", "Arin", "--tools", "Bash", "--disable-slash-commands", "--setting-sources", "", "--no-session-persistence"]
            elif mode == "lean":
                a += ["--tools", "Bash,Read,Edit,Write,Glob,Grep", "--disable-slash-commands"]
        return a + (["-c"] if again and mode != "shared" else [])

    def _codex(self, exe, env, job, line, home, cwd, base, login, model, again, mode, system, mcp, effort):
        t = lambda s: json.dumps(s)  # a JSON text is a valid TOML text
        c = ["-c", 'check_for_update_on_startup=false', "-c", 'analytics.enabled=false', "-c", 'web_search="disabled"' if mode not in saver.WHOLE or not login else 'web_search="live"']
        if mode not in saver.WHOLE:
            f = os.path.join(line.dir, f"{line.n}-rules.md")
            with open(f, "w") as o:
                o.write(system if login else "Arin")
            c += ["-c", f"model_instructions_file={t(f)}", "-c", "project_doc_max_bytes=0"]
            for x in self._codex_extras(exe):
                c += ["--disable", x]
        elif login and system:
            c += ["-c", f"developer_instructions={t(system)}"]
        if login:
            env.update(HOME="/root", CODEX_HOME="/root/.codex")  # the login refreshes itself there, so it is never copied
            c += ["-c", f"model={t(model)}"] if model else []
        else:
            env["CODEX_HOME"] = os.path.join(home, ".codex")
            os.makedirs(env["CODEX_HOME"], exist_ok=True)
            env["ARIN_LINE"] = line.key
            c += ["-c", 'model="arin"', "-c", 'model_provider="arin"', "-c", 'model_providers.arin.name="Arin"', "-c", f"model_providers.arin.base_url={t(base + '/v1')}", "-c", 'model_providers.arin.env_key="ARIN_LINE"',
                  "-c", 'model_providers.arin.wire_api="responses"', "-c", "model_providers.arin.stream_idle_timeout_ms=3600000", "-c", "model_context_window=170000"]
        if effort and login:
            c += ["-c", f"model_reasoning_effort={t(effort)}"]
        for k, v in mcp.items():
            c += ["-c", f"mcp_servers.{k}.url={t(v['url'])}"] if v.get("url") else ["-c", f"mcp_servers.{k}.command={t(v.get('command', ''))}", "-c", f"mcp_servers.{k}.args={t(v.get('args', []))}"]
        head = [exe, "exec"] + (["resume", "--last"] if again and mode != "shared" else [])
        return head + ["--json", "--skip-git-repo-check", "--dangerously-bypass-approvals-and-sandbox"] + c + [job]

    def _codex_extras(self, exe):
        """The extras this version of Codex switches on by itself. Each one adds text to every request, so they stay off here."""
        if not hasattr(self, "_extras"):
            out = subprocess.run([exe, "features", "list"], capture_output=True, text=True, timeout=60, stdin=subprocess.DEVNULL, env={**os.environ, "CODEX_HOME": self.bin}).stdout
            on = {r.split()[0] for r in out.splitlines() if r.split() and r.split()[-1] == "true"}
            self._extras = sorted(on & {"multi_agent", "multi_agent_v2", "apps", "computer_use", "browser_use", "browser_use_external", "browser_use_full_cdp_access", "image_generation", "tool_suggest", "memories", "plugins",
                                        "code_mode_host", "hooks", "goals", "guardian_approval", "enable_request_compression", "daemon_auto_start", "daemon_updates", "cli_daybreak", "collaboration_modes", "personality", "skill_mcp_dependency_install"})
        return self._extras

    def _opencode(self, exe, env, job, line, home, cwd, base, login, model, again, mode, system, mcp, effort):
        cfg = {"$schema": "https://opencode.ai/config.json", "autoupdate": False, "share": "disabled"}
        if login:
            env["HOME"] = "/root"  # its own sign-in and free models
            m = model or "opencode/big-pickle"
        else:
            for k, d in (("XDG_CONFIG_HOME", ".config"), ("XDG_DATA_HOME", ".local/share"), ("XDG_STATE_HOME", ".local/state"), ("XDG_CACHE_HOME", ".cache")):
                env[k] = os.path.join(home, d)
            cfg["provider"] = {"arin": {"npm": "@ai-sdk/openai-compatible", "name": "Arin", "options": {"baseURL": base + "/v1", "apiKey": line.key, "timeout": False},
                                        "models": {"arin": {"name": "Arin", "tool_call": True, "limit": {"context": 170000, "output": 32000}}}}}
            cfg["model"] = cfg["small_model"] = m = "arin/arin"
        if mode not in saver.WHOLE:
            cfg["agent"] = {"build": {"prompt": system if login and system else "Arin", "tools": {x: False for x in ("webfetch", "task", "todowrite", "todoread", "skill", "question", "websearch", "codesearch", "lsp")}}}
            if mode == "shared" and not login:
                cfg["agent"]["build"]["tools"].update({x: False for x in ("read", "edit", "write", "glob", "grep", "apply_patch")})
        elif login and system:
            f = os.path.join(line.dir, f"{line.n}-rules.md")
            with open(f, "w") as o:
                o.write(system)
            cfg["instructions"] = [f]
        if mcp:
            cfg["mcp"] = {k: {"type": "remote", "url": v["url"], "enabled": True, "headers": v.get("headers", {})} if v.get("url") else {"type": "local", "command": [v.get("command", "")] + v.get("args", []), "enabled": True} for k, v in mcp.items()}
        env.update(OPENCODE_CONFIG_CONTENT=json.dumps(cfg), OPENCODE_DISABLE_AUTOUPDATE="1", OPENCODE_DISABLE_LSP_DOWNLOAD="1", OPENCODE_DISABLE_DEFAULT_PLUGINS="1")
        return [exe, "run"] + (["-c"] if again and mode != "shared" else []) + ["--auto", "--format", "json", "--title", "Arin job", "-m", m]

    def _dsh(self, exe, env, job, line, home, cwd, base, login, model, again, mode, system, mcp, effort):
        env["DSH_HOME"] = os.path.join(home, ".dsh")
        d = os.path.join(env["DSH_HOME"], "profiles", "headless")
        os.makedirs(d, exist_ok=True)
        env["ARIN_LINE"] = line.key
        with open(os.path.join(d, "cordis.patch.yml"), "w") as f:
            f.write("- id: llm-pi-ai\n  config:\n    providers:\n      arin:\n        apiKeyEnv: ARIN_LINE\n        api: openai-completions\n"
                    f"        baseURL: {base}/v1\n        models:\n          - id: arin\n            contextWindow: 170000\n            maxTokens: 32000\n"
                    "- id: agent-default-model\n  config:\n    provider: arin\n    model: arin\n")
        s = os.path.join(home, "dsh-session")
        old = open(s).read().strip() if again and mode != "shared" and os.path.exists(s) else ""
        return [exe, "headless", "--json", "--permission-mode", "danger-full-access", "--approval-policy", "never"] + (["--session-id", old] if old else []) + [job]

    def _agy(self, exe, env, job, line, home, cwd, base, login, model, again, mode, system, mcp, effort):
        if login and system and mode in saver.WHOLE and not again:  # it has no other way in for them
            job = job + "\n\n(How the owner wants it)\n" + system
        a = [exe] + (["-c"] if again and mode != "shared" else []) + ["-p", job, "--dangerously-skip-permissions", "--no-server", "--output-format", "json", "--disable-slash-commands"]
        if login:
            env["HOME"] = "/root"
            return a + (["--model", model] if model else []) + (["--effort", effort] if effort else [])
        d = os.path.join(home, ".gemini", "antigravity-cli")
        os.makedirs(d, exist_ok=True)
        with open(os.path.join(d, "settings.json"), "w") as f:
            json.dump({"modelProvider": "gemini"}, f)
        env.update(GEMINI_API_KEY=line.key, GOOGLE_GEMINI_BASE_URL=base)
        return a

    # ---------------------------------------------------------------- what a harness on a login says (its own output)

    def follow(self, p, line, say):
        """Reads the output of Claude Code or Codex on a login, live, and tells the app about steps and text."""
        steps, at = {}, 0
        while True:
            alive = p.poll() is None
            with open(p.log, "rb") as f:
                f.seek(at)
                raw = f.read()
            end = raw.rfind(b"\n") + 1
            at += end
            for row in raw[:end].decode("utf8", "replace").splitlines():
                try:
                    j = json.loads(row)
                except ValueError:
                    continue
                if isinstance(j, dict):
                    self._heard(j, line, say, steps)
            if not alive:
                return
            time.sleep(0.25)

    def _heard(self, j, line, say, steps):
        n, t = line.n, j.get("type", "")

        def step(i, title, kind):
            line.count += 1
            steps[i] = (f"{n}-{line.count}", title, kind, time.time())
            say({"t": "step", "n": n, "id": steps[i][0], "kind": kind, "title": title[:400], "state": "run"})

        def done(i, out, bad):
            if i in steps:
                sid, title, kind, t0 = steps.pop(i)
                say({"t": "step", "n": n, "id": sid, "kind": kind, "title": title[:400], "state": "fail" if bad else "ok", "out": out[-4000:], "secs": round(time.time() - t0, 1)})

        if t == "assistant":  # Claude Code
            for b in (j.get("message") or {}).get("content") or []:
                if b.get("type") == "text" and b.get("text"):
                    line.last_text = b["text"]
                    say({"t": "say", "n": n, "d": b["text"]})
                elif b.get("type") == "tool_use":
                    i = b.get("input") or {}
                    kind = "cmd" if b["name"] == "Bash" else "edit" if b["name"] in ("Edit", "Write", "MultiEdit") else "read" if b["name"] == "Read" else "tool"
                    step(b["id"], i.get("command") or ({"edit": "Edit ", "read": "Read "}.get(kind, b["name"] + " ") + str(i.get("file_path") or i.get("pattern") or i.get("query") or i.get("url") or "")), kind)
        elif t == "user":
            for b in (j.get("message") or {}).get("content") or []:
                if isinstance(b, dict) and b.get("type") == "tool_result":
                    c = b.get("content")
                    done(b.get("tool_use_id"), c if isinstance(c, str) else "\n".join(x.get("text", "") for x in c or [] if isinstance(x, dict)), b.get("is_error"))
        elif t == "result":
            u = j.get("usage") or {}
            line.tin += (u.get("input_tokens") or 0) + (u.get("cache_read_input_tokens") or 0) + (u.get("cache_creation_input_tokens") or 0)
            line.cached += u.get("cache_read_input_tokens") or 0
            line.tout += u.get("output_tokens") or 0
            line.requests += j.get("num_turns") or 1
            line.finished = ("error" if j.get("is_error") else "done", j.get("result") or line.last_text)
            say({"t": "use", "n": n, **line.use()})
        elif t in ("item.started", "item.completed", "item.updated"):  # Codex
            i = j.get("item") or {}
            k, iid = i.get("type"), i.get("id")
            if k == "agent_message" and t == "item.completed":
                line.last_text = i.get("text", "")
                say({"t": "say", "n": n, "d": line.last_text})
            elif k in ("command_execution", "file_change", "mcp_tool_call", "web_search"):
                if iid not in steps and t != "item.completed" or (t == "item.completed" and iid not in steps):
                    step(iid, i.get("command") or ("Edit " + ", ".join(c.get("path", "") for c in i.get("changes") or []) if k == "file_change" else str(i.get("query") or i.get("tool") or k)), "cmd" if k == "command_execution" else "edit" if k == "file_change" else "tool")
                if t == "item.completed":
                    done(iid, i.get("aggregated_output") or "", i.get("status") == "failed" or bool(i.get("exit_code")))
        elif t == "turn.completed":
            u = j.get("usage") or {}
            line.tin += u.get("input_tokens") or 0
            line.cached += u.get("cached_input_tokens") or 0
            line.tout += u.get("output_tokens") or 0
            line.requests += 1
            line.finished = ("done", line.last_text)
            say({"t": "use", "n": n, **line.use()})
        elif t in ("turn.failed", "error") and not line.finished:
            e = j.get("error")
            line.finished = ("error", (e.get("message") if isinstance(e, dict) else None) or j.get("message") or "It stopped")


def keep_session(p, home):
    """DeepSeek Harness names its memory of a chat in its output. The next message of the chat goes on with it."""
    m = re.search(r'"sessionId"\s*:\s*"([\w-]+)"', open(p.log, errors="replace").read(20_000))
    if m:
        with open(os.path.join(home, "dsh-session"), "w") as f:
            f.write(m[1])


def last_words(p):
    """The final answer in a harness's own output, for a login without a live reader (OpenCode, Antigravity)."""
    raw = open(p.log, errors="replace").read()
    text = []
    for row in raw.splitlines():
        try:
            j = json.loads(row)
        except ValueError:
            continue
        if isinstance(j, dict):
            v = (j.get("part") or {}).get("text") if j.get("type") == "text" else j.get("response") or j.get("result") or j.get("text") if j.get("type") in (None, "final", "result") else ((j.get("item") or {}).get("text") if j.get("type") == "item.completed" and (j.get("item") or {}).get("type") == "agent_message" else None)
            if isinstance(v, str) and v.strip():
                text.append(v.strip())
    if text:
        return text[-1]
    try:
        j = json.loads(raw[raw.index("{"):])
        return str(j.get("response") or j.get("result") or "").strip()
    except (ValueError, AttributeError):
        return raw.strip()[-1500:]


def fetch(url, dest, log):
    """A download that goes on where it stopped, with its progress."""
    for turn in range(40):
        have = os.path.getsize(dest) if os.path.exists(dest) else 0
        try:
            r = urllib.request.urlopen(urllib.request.Request(url, headers={"Range": f"bytes={have}-", "User-Agent": "okhttp/4.12.0"} if have else {"User-Agent": "okhttp/4.12.0"}), timeout=60)
        except urllib.error.HTTPError as e:
            if e.code == 416:  # nothing left to fetch
                return
            if turn > 6:
                raise RuntimeError(f"The download was refused (HTTP {e.code})")
            time.sleep(3)
            continue
        except OSError as e:
            if turn > 30:
                raise RuntimeError(f"No connection ({e})")
            log("Connection lost, going on in a moment…")
            time.sleep(4)
            continue
        if r.status == 200:
            have = 0
        total, t0, at, last = have + int(r.headers.get("Content-Length") or 0), time.time(), have, 0
        try:
            with open(dest, "ab" if have else "wb") as f:
                while True:
                    b = r.read(1 << 18)
                    if not b:
                        break
                    f.write(b)
                    at += len(b)
                    if time.time() - last > 1:
                        last = time.time()
                        speed = (at - have) / max(0.1, last - t0)
                        log(f"%{at * 100 // max(1, total)} {at >> 20} of {total >> 20} MB, {speed / 1e6:.1f} MB/s")
        except OSError:
            continue
        if not total or at >= total:
            return
    raise RuntimeError("The download kept stopping. Try again on a better connection.")


def end(p):
    """Stops a harness and everything it started."""
    if p is None or p.poll() is not None:
        return
    kids = {}
    for d in os.listdir("/proc"):
        if d.isdigit():
            try:
                kids.setdefault(int(open(f"/proc/{d}/stat").read().rsplit(")", 1)[1].split()[1]), []).append(int(d))
            except (OSError, IndexError, ValueError):
                pass
    todo, order = [p.pid], []
    while todo:
        x = todo.pop()
        order.append(x)
        todo += kids.get(x, [])
    for sig in (signal.SIGTERM, signal.SIGKILL):
        for x in reversed(order):
            try:
                os.kill(x, sig)
            except OSError:
                pass
        try:
            p.wait(1.5)
        except subprocess.TimeoutExpired:
            continue


def crashed(p):
    """True if the program itself broke (a crash inside it, not an answer it gave). In Linux on a phone, Node programs do that now and then."""
    if p.poll() in (0, None):
        return False
    try:
        with open(p.log, errors="replace") as f:
            tail = f.read()[-1500:]
    except (OSError, AttributeError):
        tail = ""
    return p.returncode < 0 or p.returncode in (132, 134, 135, 136, 139) or bool(re.search(r"double free|corrupt(ed|ion)|malloc\(\)|free\(\): invalid|Segmentation fault|core dumped", tail))


def wait_for(p, stopped, tick=None):
    """Waits until a harness ends or is stopped. Returns its exit code (None = stopped)."""
    t = threading.Event()
    while p.poll() is None:
        if stopped():
            end(p)
            return None
        if tick:
            tick()
        t.wait(0.15)
    return p.returncode
