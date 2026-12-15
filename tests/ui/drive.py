#!/usr/bin/env python3
"""Walks through the app like a person would, against a scripted model, and saves screenshots."""
import http.server, json, pathlib, re, subprocess, threading, time, xml.etree.ElementTree as ET

APP = "io.github.zelo533.pocketagent"
OUT = pathlib.Path(__file__).parent / "out"
OUT.mkdir(exist_ok=True)
FINAL = """Done. The script counts the words in a file:

1. It reads the **path** from the first argument.
2. It prints the count with `wc -w`.

```sh
#!/system/bin/sh
# count the words in a file
wc -w < "$1"
```

Run it with `sh count.sh notes.txt`."""


def script(body):
    """What the fake model answers, decided by how many tools have run in this turn."""
    last = max(i for i, m in enumerate(body["messages"]) if m["role"] == "user")
    done = [m for m in body["messages"][last:] if m["role"] == "tool"]
    if "plan" in body["messages"][last]["content"].lower():
        return None, "1. Read the files\n2. Change the script\n3. Test it"
    steps = [
        ("write", {"path": "count.sh", "content": "#!/system/bin/sh\necho words\n"}),
        ("edit", {"path": "count.sh", "old": "echo words", "new": "# count the words in a file\nwc -w < \"$1\""}),
        ("bash", {"command": "echo 'one two three' > notes.txt && sh count.sh notes.txt"}),
    ]
    script.results = [m["content"] for m in done]
    return (steps[len(done)], None) if len(done) < len(steps) else (None, FINAL)


class Model(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass

    def do_GET(self):
        self.reply("application/json", json.dumps({"data": [{"id": "test/model-a"}, {"id": "test/model-b"}]}))

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        call, text = script(body)
        chunks = []
        if call:
            args = json.dumps(call[1])
            chunks.append({"tool_calls": [{"index": 0, "id": f"c{len(body['messages'])}", "function": {"name": call[0], "arguments": ""}}]})
            chunks += [{"tool_calls": [{"index": 0, "function": {"arguments": args[i:i + 20]}}]} for i in range(0, len(args), 20)]
        else:
            chunks += [{"content": text[i:i + 12]} for i in range(0, len(text), 12)]
        data = "".join("data: " + json.dumps({"choices": [{"delta": c}]}) + "\n\n" for c in chunks)
        data += 'data: {"choices":[{"delta":{},"finish_reason":"%s"}]}\n\n' % ("tool_calls" if call else "stop")
        data += 'data: {"choices":[],"usage":{"prompt_tokens":900,"completion_tokens":60}}\n\ndata: [DONE]\n\n'
        self.reply("text/event-stream", data)

    def reply(self, kind, text):
        raw = text.encode()
        self.send_response(200)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def sh(*a): return subprocess.run(["adb", *a], capture_output=True, text=True).stdout


def nodes():
    for _ in range(5):
        sh("shell", "uiautomator dump /sdcard/ui.xml")
        raw = sh("exec-out", "cat /sdcard/ui.xml")
        if raw.strip().startswith("<?xml"):
            return [n.attrib for n in ET.fromstring(raw).iter("node")]
        time.sleep(1)
    return []


def find(label, exact=True):
    for n in nodes():
        for v in (n.get("text", ""), n.get("content-desc", "")):
            if v == label or (not exact and label.lower() in v.lower()):
                a, b, c, d = map(int, re.findall(r"\d+", n["bounds"]))
                if c > a and d > b:
                    return (a + c) // 2, (b + d) // 2


def wait(label, seconds=30, exact=True):
    end = time.time() + seconds
    while time.time() < end:
        p = find(label, exact)
        if p:
            return p
        time.sleep(0.7)
    shot("failed")
    raise SystemExit(f"never appeared: {label}\nOn screen: {[n.get('text') or n.get('content-desc') for n in nodes() if n.get('text') or n.get('content-desc')]}\n" + sh("logcat", "-d", "-t", "60", "AndroidRuntime:E", "*:S"))


def tap(label, **k):
    x, y = wait(label, **k)
    sh("shell", f"input tap {x} {y}")
    time.sleep(0.8)


def enter(label, text):
    tap(label, exact=False)
    sh("shell", "input text '" + text.replace(" ", "%s") + "'")
    time.sleep(0.5)


count = 0


def shot(name):
    global count
    count += 1
    raw = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True).stdout
    (OUT / f"{count:02d}-{name}.png").write_bytes(raw)


def check(ok, what):
    print(("ok   " if ok else "FAIL ") + what, flush=True)
    if not ok:
        shot("failed")
        raise SystemExit(1)


def main():
    server = http.server.ThreadingHTTPServer(("0.0.0.0", 8089), Model)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    sh("shell", f"pm grant {APP} android.permission.POST_NOTIFICATIONS")
    sh("shell", f"am start -W -n {APP}/pocketagent.app.MainActivity")

    wait("Where should the model run?")
    shot("start")
    tap("On my own machine")
    tap("Continue")
    wait("Add a model")
    enter("Address", "10.0.2.2:8089/v1")
    sh("shell", "input keyevent 4")
    tap("Connect and list models")
    wait("test/model-a")
    shot("add-model")
    tap("test/model-a")
    wait("Save and use")
    tap("Save and use")
    wait("What should we work on?")
    shot("empty")
    check(True, "first start and adding a server")

    enter("Ask, or type / for commands", "Write a word counter")
    tap("Send")
    wait("Allow")
    shot("approve-write")
    tap("Allow")
    wait("Edit count.sh")
    shot("approve-edit")
    tap("Allow")
    wait("Run this command?")
    shot("approve-command")
    tap("Allow")
    wait("Done. The script", exact=False)
    time.sleep(1)
    shot("answer")
    check(len(script.results) == 3 and script.results[2].strip() == "3", f"write, edit and command ran for real: {script.results}")

    tap("New conversation")
    wait("What should we work on?")
    enter("Ask, or type / for commands", "/pl")
    wait("/plan")
    shot("commands")
    tap("/plan")
    wait("Plan")
    enter("Ask, or type / for commands", "Make a plan")
    tap("Send")
    wait("Read the files", exact=False)
    check(True, "plan mode")

    tap("Conversations")
    wait("Settings")
    shot("drawer")
    tap("Settings")
    wait("Phone abilities")
    shot("settings")
    for page, name in (("Models", "models"), ("Permissions", "permissions"), ("Phone abilities", "abilities"), ("Plugins", "plugins")):
        tap(page)
        time.sleep(0.6)
        shot(name)
        tap("Back")
    check(True, "settings pages open")

    sh("shell", "cmd uimode night yes")
    tap("Back")
    time.sleep(1)
    tap("Conversations")
    tap("Write a word counter")
    time.sleep(1.5)
    shot("dark")
    sh("shell", "settings put system font_scale 1.5")
    time.sleep(2)
    shot("large-text")
    sh("shell", f"am force-stop {APP}")
    sh("shell", f"am start -W -n {APP}/pocketagent.app.MainActivity")
    tap("Conversations")
    wait("Write a word counter")
    check(True, "conversations survive a restart")
    crash = sh("logcat", "-d", "AndroidRuntime:E", "*:S")
    check("FATAL EXCEPTION" not in crash, "no crash" + ("" if "FATAL" not in crash else "\n" + crash[-3000:]))


if __name__ == "__main__":
    main()
