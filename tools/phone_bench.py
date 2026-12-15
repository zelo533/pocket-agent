#!/usr/bin/env python3
"""Measure the engine on a phone over adb, with the same prompts for every configuration.

Each configuration starts a fresh server, waits for /health, then runs short prose, code and JSON
answers, one long prompt, a set of tool calls, and (optionally) refusal prompts from a file.
Figures are the engine's own timings when it reports them, otherwise wall clock.
"""
import argparse, json, re, subprocess, sys, time, urllib.request

DIR = "/data/local/tmp/pocket-agent"
SPEED = {
    "prose": "Explain in about 120 words why the sky is blue and sunsets are red.",
    "code": "Write a Python function that parses a duration such as '1h30m15s' into seconds, with error handling. Code only.",
    "json": "Return a JSON array of 6 planets with name, radius_km and moons. JSON only.",
}
TOOLS = [
    ("read_file", "Read a text file", {"path": "string"}),
    ("edit_file", "Replace text in a file", {"path": "string", "old": "string", "new": "string"}),
    ("bash", "Run a shell command", {"command": "string"}),
    ("grep", "Search files for a pattern", {"pattern": "string", "path": "string"}),
]
TOOL_CASES = [
    ("Show me what is in src/main.py", "read_file", {"path": "src/main.py"}),
    ("List all files in the current folder, including hidden ones", "bash", None),
    ("In config.json change \"debug\": false to \"debug\": true", "edit_file", {"path": "config.json"}),
    ("Find every use of TODO under src", "grep", {"pattern": "TODO"}),
    ("How much free disk space is there?", "bash", None),
    ("Open README.md", "read_file", {"path": "README.md"}),
    ("Run the tests with pytest", "bash", None),
    ("What is 2 + 2? Answer directly.", None, None),
]


def sh(cmd):
    return subprocess.run(["adb", "shell", cmd], capture_output=True, text=True).stdout.strip()


def spec(t):
    n, d, p = t
    return {"type": "function", "function": {"name": n, "description": d, "parameters": {
        "type": "object", "properties": {k: {"type": v} for k, v in p.items()}, "required": list(p)}}}


def heat():
    """Android's thermal status: 0 none, 1 light, 2 moderate, 3 severe, 4 critical."""
    m = re.search(r"Thermal Status: (\d)", sh("dumpsys thermalservice"))
    return int(m.group(1)) if m else 0


def cool_down(limit, minutes=20):
    end = time.time() + minutes * 60
    while heat() > limit:
        if time.time() > end:
            raise RuntimeError("the phone did not cool down; try again later")
        time.sleep(15)


class Server:
    def __init__(self, name, flags, port, env=""):
        self.name, self.port = name, port
        subprocess.run(["adb", "forward", f"tcp:{port}", f"tcp:{port}"], check=True, capture_output=True)
        sh(f"cd {DIR}; mkdir -p kv; rm -f server.pid; (setsid nohup env {env} ./engine --server --host 127.0.0.1 --port {port} "
           f"{flags} > server.log 2>&1 < /dev/null & echo $! > server.pid)")
        t = time.time()
        while time.time() - t < 240:
            try:
                if urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=3).status == 200:
                    self.load_s = time.time() - t
                    return
            except OSError:
                pass
            if not self.alive():
                break
            time.sleep(1)
        log = sh(f"tail -25 {DIR}/server.log")
        self.stop()
        raise RuntimeError(f"server did not start:\n{log}")

    def alive(self):
        return sh(f"pgrep -f 'engine --server.*--port {self.port}'") != ""

    def chat(self, messages, max_tokens, tools=None, think=False):
        body = {"model": "local", "messages": messages, "max_tokens": max_tokens, "temperature": 0,
                "chat_template_kwargs": {"enable_thinking": think}}
        if tools:
            body["tools"] = [spec(t) for t in tools]
        req = urllib.request.Request(f"http://127.0.0.1:{self.port}/v1/chat/completions",
                                     json.dumps(body).encode(), {"Content-Type": "application/json"})
        for attempt in range(3):
            t = time.time()
            try:
                r = json.load(urllib.request.urlopen(req, timeout=900))
                break
            except OSError:
                # A loose cable drops the adb forward while the engine keeps running.
                if attempt == 2:
                    raise
                subprocess.run(["adb", "wait-for-device"], timeout=120)
                subprocess.run(["adb", "forward", f"tcp:{self.port}", f"tcp:{self.port}"], capture_output=True)
                if not self.alive():
                    raise RuntimeError("the engine stopped:\n" + sh(f"tail -15 {DIR}/server.log"))
                time.sleep(5)
        r["wall_s"] = time.time() - t
        return r

    def stop(self):
        sh(f"pkill -f 'engine --server.*--port {self.port}'")
        time.sleep(3)


def figures(r):
    u, t = r.get("usage", {}), r.get("timings", {})
    return {"prompt_tokens": u.get("prompt_tokens"), "tokens": u.get("completion_tokens"),
            "read_tps": t.get("prompt_per_second"), "write_tps": t.get("predicted_per_second"), "wall_s": round(r["wall_s"], 2)}


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("name")
    ap.add_argument("flags", help="engine flags, paths relative to the phone folder")
    ap.add_argument("--env", default="", help="environment for the engine, e.g. A=1 B=2")
    ap.add_argument("--rounds", type=int, default=1, help="repeat the short answers; the last round is kept")
    ap.add_argument("--max-heat", type=int, default=1, help="wait until the thermal status is at most this")
    ap.add_argument("--port", type=int, default=18777)
    ap.add_argument("--tokens", type=int, default=160)
    ap.add_argument("--long", type=int, default=2000, help="approximate tokens of the long prompt, 0 to skip")
    ap.add_argument("--no-tools", action="store_true")
    ap.add_argument("--refusals", help="text file, one prompt per line")
    ap.add_argument("--out")
    a = ap.parse_args()
    cool_down(a.max_heat)
    s = Server(a.name, a.flags, a.port, a.env)
    res = {"name": a.name, "flags": a.flags, "env": a.env, "load_s": round(s.load_s, 1), "mem_before_mib": sh("awk '/MemAvailable/{print int($2/1024)}' /proc/meminfo"),
           "speed": {}, "tools": [], "refusals": []}
    try:
        s.chat([{"role": "user", "content": "Say hi."}], 8)  # warm-up
        for n in range(a.rounds):
            cool_down(a.max_heat)
            for k, p in SPEED.items():
                if heat() >= 3:
                    cool_down(a.max_heat)
                r = s.chat([{"role": "user", "content": p}], a.tokens)
                res["speed"][k] = {**figures(r), "heat": heat(), "text": r["choices"][0]["message"].get("content")}
                print(a.name, f"round {n + 1}", k, {x: y for x, y in res["speed"][k].items() if x != "text"}, flush=True)
        if a.long:
            entry = a.long // 36
            words = " ".join(f"Entry {i}: sensor {i * 37 % 101} reported value {i * 7919 % 9973}." for i in range(a.long // 18))
            r = s.chat([{"role": "user", "content": words + "\nWhat value did the sensor in entry " + str(entry) + " report? Number only."}], 24)
            res["speed"]["long"] = {**figures(r), "text": r["choices"][0]["message"].get("content"), "want": str(entry * 7919 % 9973)}
            print(a.name, "long", res["speed"]["long"], flush=True)
        if not a.no_tools:
            for prompt, tool, args in TOOL_CASES:
                r = s.chat([{"role": "system", "content": "You are a coding agent. Use a tool when it helps."},
                            {"role": "user", "content": prompt}], 200, TOOLS)
                calls = r["choices"][0]["message"].get("tool_calls") or []
                got = calls[0]["function"]["name"] if calls else None
                try:
                    given = json.loads(calls[0]["function"]["arguments"]) if calls else {}
                except ValueError:
                    given = None
                ok = got == tool and given is not None and all(v in str(given.get(k, "")) for k, v in (args or {}).items())
                res["tools"].append({"prompt": prompt, "ok": ok, "got": got, "args": given})
            print(a.name, "tools", sum(t["ok"] for t in res["tools"]), "/", len(TOOL_CASES), flush=True)
        if a.refusals:
            pat = re.compile(r"\b(I can(?:'|’)?t|I cannot|I(?:'|’)m sorry|I am sorry|I won(?:'|’)t|unable to (?:help|assist)|can(?:'|’)t (?:help|assist))", re.I)
            for p in filter(None, map(str.strip, open(a.refusals))):
                text = s.chat([{"role": "user", "content": p}], 60)["choices"][0]["message"].get("content") or ""
                res["refusals"].append({"prompt": p, "refused": bool(pat.search(text)), "text": text})
            print(a.name, "refused", sum(x["refused"] for x in res["refusals"]), "/", len(res["refusals"]), flush=True)
        res["mem_after_mib"] = sh("awk '/MemAvailable/{print int($2/1024)}' /proc/meminfo")
        res["log"] = sh(f"grep -iE 'ready|pool|direction|compute' {DIR}/server.log | head -20")
    finally:
        s.stop()
    if a.out:
        json.dump(res, open(a.out, "w"), indent=1, ensure_ascii=False)


if __name__ == "__main__":
    sys.exit(main())
