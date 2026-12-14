"""The test's stand-in for orange's HTTP side and for ntfy (deployer-test.sh).

Serves on 127.0.0.1 at a free port, which it writes to <state>/port. GET /actuator/health and GET /api/status answer
from <state>/health: "UP" is 200, anything else (or no file) is 503. Any POST is a push to ntfy: it is appended to
<state>/pushes as one JSON line (path, Title, Priority, Authorization, body) and answered 200.
"""
import http.server
import json
import os
import sys

STATE = sys.argv[1]


def health():
    try:
        with open(os.path.join(STATE, "health")) as f:
            return f.read().strip()
    except OSError:
        return "none"


class Handler(http.server.BaseHTTPRequestHandler):
    def _answer(self, code, body):
        data = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        up = health() == "UP"
        if self.path == "/actuator/health":
            self._answer(200 if up else 503, json.dumps({"status": "UP" if up else "DOWN"}))
        elif self.path == "/api/status":
            self._answer(200 if up else 503, json.dumps({"ok": up}))
        else:
            self._answer(404, "{}")

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length).decode("utf-8", "replace")
        line = {
            "path": self.path,
            "title": self.headers.get("Title"),
            "priority": self.headers.get("Priority"),
            "authorization": self.headers.get("Authorization"),
            "body": body,
        }
        with open(os.path.join(STATE, "pushes"), "a") as f:
            f.write(json.dumps(line) + "\n")
        self._answer(200, "{}")

    def log_message(self, *args):
        pass


server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
with open(os.path.join(STATE, "port.tmp"), "w") as f:
    f.write(str(server.server_address[1]))
os.replace(os.path.join(STATE, "port.tmp"), os.path.join(STATE, "port"))
server.serve_forever()
