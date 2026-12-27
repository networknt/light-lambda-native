#!/usr/bin/env python3
"""Run a native Lambda against its packaged configuration and a loopback Runtime API."""
import http.server
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
import zipfile


ROOT = Path(__file__).resolve().parents[1]
EVENTS = [
    ("/health", {}, 200),
    ("/smoke-cors", {"Origin": "https://unlisted.invalid"}, 403),
]


class RuntimeApi(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/2018-06-01/runtime/invocation/next":
            self.send_error(404)
            return
        path, headers, _ = EVENTS[len(self.server.results)]
        payload = json.dumps({"path": path, "httpMethod": "GET", "headers": headers,
                              "requestContext": {"identity": {"sourceIp": "127.0.0.1"}}}).encode()
        self.send_response(200)
        self.send_header("lambda-runtime-aws-request-id", "packaged-smoke")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        self.server.results.append((self.path, json.loads(body)))
        self.send_response(202)
        self.send_header("Content-Length", "0")
        self.end_headers()


def run(directory):
    jars = [jar for jar in (ROOT / "target").glob("lambda-native-*.jar")
            if not jar.name.endswith(("-sources.jar", "-javadoc.jar"))]
    if len(jars) != 1:
        raise RuntimeError("Expected one shaded lambda-native JAR in target")
    # Supply the external config directory used by bootstrap, without test overrides.
    with zipfile.ZipFile(jars[0]) as jar:
        for name in jar.namelist():
            if name.startswith("config/") and name.count("/") == 1 and name.endswith((".yml", ".yaml", ".json")):
                (directory / Path(name).name).write_bytes(jar.read(name))

    binary = ROOT / "target/custom-runtime/lambda-native"
    with http.server.HTTPServer(("127.0.0.1", 0), RuntimeApi) as server:
        server.results = []
        server.timeout = 0.5
        env = dict(os.environ, AWS_LAMBDA_RUNTIME_API=f"127.0.0.1:{server.server_port}",
                   _HANDLER="com.networknt.aws.lambda.app.LambdaApp", AWS_EC2_METADATA_DISABLED="true")
        process = subprocess.Popen([str(binary), f"-Dlight-4j-config-dir={directory}"], env=env, cwd=directory)
        try:
            deadline = time.monotonic() + 45
            while len(server.results) < len(EVENTS):
                if process.poll() is not None or time.monotonic() >= deadline:
                    raise RuntimeError("Native runtime exited or timed out before completing requests")
                server.handle_request()
            for (route, _, expected), (endpoint, response) in zip(EVENTS, server.results):
                if not endpoint.endswith("/response") or response.get("statusCode") != expected:
                    raise AssertionError(f"{route} expected {expected}, received {endpoint} {response.get('statusCode')}")
                if expected == 403 and json.loads(response["body"]).get("code") != "ERR10092":
                    raise AssertionError("Expected the CORS handler to reject the unlisted origin")
                print(f"{route} returned {expected}")
        finally:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="packaged-handlers-") as tmp:
        run(Path(tmp))
