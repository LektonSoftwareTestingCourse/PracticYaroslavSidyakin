import collections
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import threading
import time
from urllib.parse import urlsplit

UPSTREAM = urlsplit(os.environ["UPSTREAM"])
EVIDENCE = Path(os.environ["EVIDENCE"])
EVIDENCE.parent.mkdir(parents=True, exist_ok=True)
LOCK = threading.Lock()
PHASE = "setup"
ROWS = []
HOP_HEADERS = {"connection", "keep-alive", "te", "trailer", "transfer-encoding", "upgrade", "http2-settings",
               "proxy-connection", "proxy-authenticate", "proxy-authorization"}
BUCKETS = (.005, .01, .025, .05, .075, .1, .25, .5, .75, 1, 1.5, 2, 3, 5, 10)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, pattern, *args):
        pass

    def send(self, status, content, kind="application/json", headers=()):
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(content)))
        for name, value in headers:
            if name.lower() not in HOP_HEADERS | {"content-length", "content-type", "server", "date"}:
                self.send_header(name, value)
        self.end_headers()
        self.wfile.write(content)

    def read_body(self):
        if "chunked" not in self.headers.get("Transfer-Encoding", "").lower():
            return self.rfile.read(int(self.headers.get("Content-Length", 0)))
        chunks = []
        while True:
            size = int(self.rfile.readline().split(b";", 1)[0].strip(), 16)
            if not size:
                while self.rfile.readline().strip():
                    pass
                return b"".join(chunks)
            chunks.append(self.rfile.read(size))
            self.rfile.read(2)

    def do_GET(self):
        if self.path == "/__observer/ready":
            self.send(200, b'{}')
        elif self.path == "/__observer/results":
            with LOCK:
                rows = list(ROWS)
                EVIDENCE.write_text("".join(json.dumps(row) + "\n" for row in rows))
            self.send(200, json.dumps(rows).encode())
        elif self.path == "/__observer/metrics":
            with LOCK:
                rows = list(ROWS)
            lines = []
            for phase in sorted({row["phase"] for row in rows}):
                group = [row for row in rows if row["phase"] == phase]
                labels = 'phase="' + phase + '"'
                codes = collections.Counter(row["responseCode"] for row in group)
                for code, count in sorted(codes.items()):
                    lines.append(f'load_requests_total{{{labels},response_code="{code}"}} {count}')
                for bound in BUCKETS:
                    count = sum(row["duration_seconds"] <= bound for row in group)
                    lines.append(f'load_request_seconds_bucket{{{labels},le="{bound}"}} {count}')
                lines.append(f'load_request_seconds_bucket{{{labels},le="+Inf"}} {len(group)}')
                lines.append(f'load_request_seconds_count{{{labels}}} {len(group)}')
                lines.append(f'load_request_seconds_sum{{{labels}}} {sum(row["duration_seconds"] for row in group)}')
            self.send(200, ("\n".join(lines) + "\n").encode(), "text/plain; version=0.0.4")
        else:
            self.forward()

    def do_POST(self):
        global PHASE
        if self.path == "/__observer/phase":
            body = json.loads(self.read_body())
            with LOCK:
                PHASE = body["phase"]
                changed = time.time()
            self.send(200, json.dumps({"phase": PHASE, "at": changed}).encode())
        else:
            self.forward()

    def forward(self):
        body = self.read_body()
        with LOCK:
            phase = PHASE
        started = time.time()
        clock = time.perf_counter()
        headers = {name: value for name, value in self.headers.items()
                   if name.lower() not in HOP_HEADERS | {"host", "content-length"}}
        connection = http.client.HTTPConnection(UPSTREAM.hostname, UPSTREAM.port or 80, timeout=30)
        try:
            connection.request(self.command, self.path, body=body, headers=headers)
            response = connection.getresponse()
            content = response.read()
            status, kind = response.status, response.getheader("Content-Type", "application/json")
            response_headers = response.getheaders()
        except (OSError, http.client.HTTPException) as error:
            status, kind = 502, "application/json"
            response_headers = []
            content = json.dumps({"observerError": str(error)}).encode()
        finally:
            connection.close()
        duration = time.perf_counter() - clock
        if self.command == "POST" and self.path == "/api/transactions":
            request = json.loads(body)
            try:
                result = json.loads(content)
            except (ValueError, UnicodeDecodeError):
                result = {"raw": content.decode(errors="replace")}
            row = {"phase": phase, "started_at": started, "duration_seconds": duration,
                   "http_status": status, "responseCode": str(result.get("responseCode", "MISSING")),
                   "request": request, "response": result}
            with LOCK:
                ROWS.append(row)
        self.send(status, content, kind, response_headers)


ThreadingHTTPServer(("0.0.0.0", 8080), Handler).serve_forever()
