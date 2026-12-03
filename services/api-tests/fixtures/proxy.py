import http.client
import json
import select
import socket
import socketserver
import threading
from collections import Counter
from datetime import datetime, timezone
from fnmatch import fnmatchcase
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit


HOP_HEADERS = {
    "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
    "te", "trailer", "transfer-encoding", "upgrade", "content-length", "host",
}
HTTP_TARGETS = {
    "cards": (8081, "card-management", 8080),
    "authorization": (8083, "authorization", 8080),
    "gateway": (8080, "gateway", 8080),
}


class FaultState:
    def __init__(self):
        self.lock = threading.RLock()
        self.faults = {}
        self.requests = Counter()
        self.by_path = {target: Counter() for target in HTTP_TARGETS}
        self.broker_enabled = True
        self.broker_connections = set()

    def reset(self):
        with self.lock:
            self.faults.clear()
            self.requests.clear()
            self.by_path = {target: Counter() for target in HTTP_TARGETS}
            self.broker_enabled = True

    def fault_for(self, target, method, path):
        with self.lock:
            self.requests[target] += 1
            self.by_path[target][f"{method} {path}"] += 1
            fault = self.faults.get(target)
            if fault is None:
                return None
            if fault.get("method") not in (None, method):
                return None
            if not fnmatchcase(path, fault.get("path", "*")):
                return None
            return fault.copy()

    def request_counts(self):
        with self.lock:
            return {
                **{target: self.requests[target] for target in HTTP_TARGETS},
                "byPath": {target: dict(counts) for target, counts in self.by_path.items()},
            }

    def set_broker_enabled(self, enabled):
        with self.lock:
            self.broker_enabled = enabled
            connections = tuple(self.broker_connections) if not enabled else ()
        for connection in connections:
            close_socket(connection)

    def track_broker_connection(self, connection):
        with self.lock:
            if not self.broker_enabled:
                return False
            self.broker_connections.add(connection)
            return True

    def forget_broker_connections(self, *connections):
        with self.lock:
            self.broker_connections.difference_update(connections)


def close_socket(connection):
    try:
        connection.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass
    connection.close()


class JsonHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        return

    def read_body(self):
        if "chunked" in self.headers.get("Transfer-Encoding", "").lower():
            body = bytearray()
            while True:
                length = int(self.rfile.readline().split(b";", 1)[0].strip(), 16)
                if length == 0:
                    while self.rfile.readline().strip():
                        pass
                    return bytes(body)
                chunk = self.rfile.read(length)
                if len(chunk) != length or self.rfile.read(2) != b"\r\n":
                    raise ValueError("Invalid chunked request body")
                body.extend(chunk)
        return self.rfile.read(int(self.headers.get("Content-Length", "0")))

    def write_response(self, status, body, headers=()):
        self.send_response(status)
        for name, value in headers:
            if name.lower() not in HOP_HEADERS | {"server", "date"}:
                self.send_header(name, value)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD":
            try:
                self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError):
                pass

    def write_json(self, status, body):
        encoded = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.write_response(status, encoded, (("Content-Type", "application/json"),))


class ProxyHandler(JsonHandler):
    def forward(self):
        try:
            body = self.read_body()
            path = urlsplit(self.path).path
            fault = self.server.state.fault_for(self.server.target, self.command, path)
            if fault is not None:
                if fault.get("disconnect", False):
                    self.close_connection = True
                    close_socket(self.connection)
                    return
                fault_body = fault["body"]
                if fault_body is None:
                    encoded = b""
                elif isinstance(fault_body, str):
                    encoded = fault_body.encode("utf-8")
                else:
                    encoded = json.dumps(fault_body, ensure_ascii=False).encode("utf-8")
                self.write_response(fault["status"], encoded, (
                    ("Content-Type", fault.get("contentType", "application/json")),
                ))
                return

            headers = {name: value for name, value in self.headers.items() if name.lower() not in HOP_HEADERS}
            connection = http.client.HTTPConnection(*self.server.upstream, timeout=10)
            try:
                connection.request(self.command, self.path, body=body, headers=headers)
                response = connection.getresponse()
                self.write_response(response.status, response.read(), response.getheaders())
            finally:
                connection.close()
        except (OSError, ValueError, http.client.HTTPException) as error:
            self.write_json(503, {
                "error": "DOWNSTREAM_UNAVAILABLE",
                "message": str(error),
                "timestamp": datetime.now(timezone.utc).isoformat(),
                "serviceName": self.server.target,
                "retryAfterMs": None,
            })

    do_GET = forward
    do_POST = forward
    do_PUT = forward
    do_PATCH = forward
    do_DELETE = forward
    do_OPTIONS = forward
    do_HEAD = forward


class ProxyServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, address, target, upstream, state):
        self.target = target
        self.upstream = upstream
        self.state = state
        super().__init__(address, ProxyHandler)


class AdminHandler(JsonHandler):
    def do_GET(self):
        path = urlsplit(self.path).path
        if path == "/health":
            self.write_json(200, {"status": "ok"})
        elif path == "/requests":
            self.write_json(200, self.server.state.request_counts())
        else:
            self.write_json(404, {"error": "Unknown admin endpoint"})

    def do_POST(self):
        try:
            encoded = self.read_body()
            path = urlsplit(self.path).path
            if path == "/reset":
                self.server.state.reset()
                self.write_json(200, {"status": "ok"})
                return

            if not path.startswith("/faults/"):
                self.write_json(404, {"error": "Unknown admin endpoint"})
                return
            target = path.removeprefix("/faults/")
            if target not in (*HTTP_TARGETS, "broker"):
                self.write_json(404, {"error": "Unknown fault target"})
                return

            configuration = json.loads(encoded)
            if not isinstance(configuration, dict):
                raise ValueError("Fault configuration must be a JSON object")
            if target == "broker":
                if type(configuration.get("enabled")) is not bool:
                    raise ValueError("Field 'enabled' must be a boolean")
                self.server.state.set_broker_enabled(configuration["enabled"])
            else:
                status = configuration.get("status")
                if type(status) is not int or not 200 <= status <= 599:
                    raise ValueError("Field 'status' must be an integer between 200 and 599")
                if "body" not in configuration:
                    raise ValueError("Field 'body' is required")
                if "path" in configuration and not isinstance(configuration["path"], str):
                    raise ValueError("Field 'path' must be a string")
                if "method" in configuration:
                    if not isinstance(configuration["method"], str):
                        raise ValueError("Field 'method' must be a string")
                    configuration["method"] = configuration["method"].upper()
                if "disconnect" in configuration and type(configuration["disconnect"]) is not bool:
                    raise ValueError("Field 'disconnect' must be a boolean")
                with self.server.state.lock:
                    self.server.state.faults[target] = configuration
            self.write_json(200, {"status": "ok"})
        except (ValueError, UnicodeDecodeError) as error:
            self.write_json(400, {"error": str(error)})


class AdminServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, address, state):
        self.state = state
        super().__init__(address, AdminHandler)


class BrokerRelayHandler(socketserver.BaseRequestHandler):
    def handle(self):
        client = self.request
        state = self.server.state
        upstream = None
        try:
            if not state.track_broker_connection(client):
                return
            upstream = socket.create_connection(self.server.upstream, timeout=3)
            upstream.settimeout(None)
            if not state.track_broker_connection(upstream):
                return
            while True:
                readable, _, _ = select.select((client, upstream), (), (), 0.5)
                for source in readable:
                    data = source.recv(65536)
                    if not data:
                        return
                    destination = upstream if source is client else client
                    destination.sendall(data)
        except (OSError, ValueError):
            pass
        finally:
            state.forget_broker_connections(client, upstream)
            close_socket(client)
            if upstream is not None:
                close_socket(upstream)


class BrokerRelayServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, address, upstream, state):
        self.upstream = upstream
        self.state = state
        super().__init__(address, BrokerRelayHandler)


def main():
    state = FaultState()
    servers = (
        *(ProxyServer(("0.0.0.0", port), target, (host, upstream_port), state)
          for target, (port, host, upstream_port) in HTTP_TARGETS.items()),
        BrokerRelayServer(("0.0.0.0", 5672), ("rabbitmq", 5672), state),
    )
    for server in servers:
        threading.Thread(target=server.serve_forever, daemon=True).start()
    admin = AdminServer(("0.0.0.0", 9000), state)
    try:
        admin.serve_forever()
    finally:
        admin.server_close()
        for server in servers:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    main()
