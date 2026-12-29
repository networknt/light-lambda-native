"""Offline checks only. These examples cannot qualify a deployed gateway."""

import base64
import gzip
import http.client
import http.server
import json
import threading
import unittest
from unittest.mock import patch
import uuid

import gateway_matrix as matrix


class GatewayMatrixTest(unittest.TestCase):
    def test_template_cannot_pass(self):
        report = matrix.template("master")
        self.assertTrue(matrix.check(report))
        self.assertIn("explicit/response-gzip", matrix.check(report))

    def test_each_profile_has_complete_case_set(self):
        for profile in ("explicit", "wildcard"):
            rows = matrix.cases(profile)
            for method in ("POST", "PUT", "PATCH", "DELETE"):
                self.assertTrue(rows[f"proxy-{method}"]["proxy_base64"])
                for handler in ("validator", "sanitizer"):
                    self.assertEqual(415, rows[f"{handler}-gzip-{method}"]["status"])
            for header in ("authorization", "scope", "caller", "api-key", "swt-id", "swt-secret"):
                self.assertEqual(7, sum(key.startswith(header + "/") for key in rows))

    def test_byte_fixtures(self):
        self.assertEqual(matrix.JSON, gzip.decompress(matrix.GZIP))
        self.assertNotEqual(matrix.JSON, matrix.SANITIZED)
        self.assertEqual({"name": "O\\'Brien"}, json.loads(matrix.SANITIZED))
        self.assertIn(b"\xff", matrix.BINARY)

    def test_wire_comparison_preserves_cookie_fields_and_encoded_bytes(self):
        headers = [("content-TYPE", "application/json"), ("Content-Encoding", "gzip")]
        headers.extend(("Set-Cookie", cookie) for cookie in reversed(matrix.COOKIES))
        expected = matrix.cases("explicit")["response-gzip"]
        observation = matrix.wire(headers, matrix.GZIP)
        for key, value in observation.items():
            self.assertEqual(expected[key], value)
        joined = headers[:2] + [("Set-Cookie", ", ".join(matrix.COOKIES))]
        self.assertFalse(matrix.wire(joined, matrix.GZIP)["cookies_separate"])
        for wrong in (matrix.JSON, base64.b64encode(matrix.GZIP)):
            self.assertNotEqual(expected["client_sha256"], matrix.wire(headers, wrong)["client_sha256"])

    def capture_fixture(self, text=matrix.TEXT, declared_length=None):
        observed = {}

        class Fixture(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                name = self.path.removeprefix("/stage/response-")
                body, media, encoding, _ = matrix.RESPONSES[name]
                observed[name] = (self.headers.get_all("X-Fixture"), self.headers["Accept"],
                                  self.headers.get_all("Accept-Encoding"))
                self.send_response(200)
                self.send_header("Content-Type", media)
                if name == "text":
                    body = text
                    if declared_length is not None:
                        self.send_header("Content-Length", str(declared_length))
                if encoding:
                    self.send_header("Content-Encoding", encoding)
                for cookie in matrix.COOKIES:
                    self.send_header("Set-Cookie", cookie)
                self.send_header("x-amzn-RequestId", str(uuid.uuid4()))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        with http.server.HTTPServer(("127.0.0.1", 0), Fixture) as server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                with patch("http.client.HTTPSConnection", http.client.HTTPConnection):
                    rows = dict(matrix.capture(f"https://127.0.0.1:{server.server_port}/stage/"))
            finally:
                server.shutdown()
                thread.join()
        return observed, rows

    def test_capture_over_loopback(self):
        observed, rows = self.capture_fixture(declared_length=len(matrix.TEXT))
        for name, (_, _, encoding, accept) in matrix.RESPONSES.items():
            self.assertEqual((["one", "two"], accept, [encoding or "identity"]), observed[name])
            key = "response-" + name
            row = rows[key]
            self.assertTrue(matrix.valid_id(row.pop("request_id")))
            for field, value in row.items():
                self.assertEqual(matrix.cases("explicit")[key][field], value)
            self.assertNotIn("calls", row)

    def test_capture_rejects_short_body_even_when_fixture_bytes_match(self):
        with self.assertRaisesRegex(ValueError, "Incomplete fixture"):
            self.capture_fixture(declared_length=100)

    def test_capture_size_limit_without_content_length(self):
        body = b"x" * 65536
        _, rows = self.capture_fixture(text=body)
        self.assertEqual(matrix.digest(body), rows["response-text"]["client_sha256"])
        with self.assertRaisesRegex(ValueError, "Unexpected fixture size"):
            self.capture_fixture(text=body + b"x")

    def test_capture_requires_plain_https_base_url(self):
        for url in ("http://example.org", "https://user@example.org", "https://example.org/?key=test"):
            with self.assertRaises(ValueError):
                list(matrix.capture(url))

    def test_missing_duplicate_and_changed_evidence(self):
        report = matrix.template("2.x")
        for profile, rows in report["profiles"].items():
            for name, expected in matrix.cases(profile).items():
                rows[name].update(expected, request_id=uuid.uuid4().hex)
        errors = matrix.check(report)
        self.assertEqual(["build", "deployment", "cleanup"], list(errors))
        report["build"].update(commit="a" * 40, native_sha256="b" * 64, zip_sha256="c" * 64,
                               dependencies_sha256="d" * 64, validator_sha256="e" * 64,
                               validator_version="2.5.2-20261230.000000-6", graalvm_version="25.0.1",
                               validator_migrated=True)
        report["deployment"].update(runtime="provided.al2023", architecture="arm64", api="REST",
                                    payload="1.0", deployed_zip_matches=True,
                                    explicit_settings_sha256="f" * 64, wildcard_settings_sha256="a" * 64)
        report["cleanup"] = True
        self.assertEqual({}, matrix.check(report))
        report["build"]["validator_version"] = "2.5.2-SNAPSHOT"
        self.assertIn("build", matrix.check(report))
        rows = report["profiles"]["explicit"]
        del rows["query-first"]
        rows["proxy-PUT"]["proxy_base64"] = 1
        rows["proxy-PATCH"]["backend_sha256"] = "0" * 64
        rows["binary-DELETE"]["calls"] = 2
        rows["response-text"]["request_id"] = rows["response-binary"]["request_id"]
        errors = matrix.check(report)
        for name in ("query-first", "proxy-PUT", "proxy-PATCH", "binary-DELETE"):
            self.assertIn("explicit/" + name, errors)
        self.assertIn("request_id", str(errors))

    def test_gateway_rejection_and_hidden_ambiguity(self):
        expected = matrix.cases("wildcard")["scope/mixed-ab"]
        row = dict(expected, request_id=uuid.uuid4().hex)
        self.assertFalse(matrix.mismatches(row, expected))
        row.update(gateway="rejected", status=403)
        self.assertFalse(matrix.mismatches(row, expected))
        row.update(status=404)
        self.assertIn("status", matrix.mismatches(row, expected))
        row.update(calls=1)
        self.assertIn("calls", matrix.mismatches(row, expected))
        row.update(gateway="combined", status=200)
        self.assertIn("gateway", matrix.mismatches(row, expected))
        row.update(gateway="preserved", status=400, calls=0, unverified_forwarded=True)
        self.assertIn("unverified_forwarded", matrix.mismatches(row, expected))

    def test_duplicate_json_keys_are_rejected(self):
        with self.assertRaises(ValueError):
            json.loads('{"calls": 2, "calls": 1}', object_pairs_hook=matrix.unique_fields)

    def test_summary_only_exports_checksums_declared_for_each_case(self):
        report = matrix.template("master")
        rows = report["profiles"]["explicit"]
        rows["swt-secret/single"].update(backend_sha256="a" * 64, client_sha256="b" * 64)
        rows["proxy-PUT"].update(backend_sha256="c" * 64, client_sha256="d" * 64)
        rows["response-text"].update(backend_sha256="e" * 64, client_sha256="f" * 64)
        errors = matrix.check(report)
        self.assertIn("unexpected field", errors["explicit/swt-secret/single"])
        lines = list(matrix.summary(report, errors))
        hashes = {line.split("\t")[0]: line.split("\t")[6:8] for line in lines}
        self.assertEqual(["-", "-"], hashes["explicit/swt-secret/single"])
        self.assertEqual(["c" * 64, "-"], hashes["explicit/proxy-PUT"])
        self.assertEqual(["e" * 64, "f" * 64], hashes["explicit/response-text"])
        for digit in "abd":
            self.assertNotIn(digit * 64, "\n".join(lines))

    def test_do_not_echo_unexpected_input(self):
        report = matrix.template("master")
        report["profiles"]["explicit"]["private"] = {"secret": "sensitive"}
        report["profiles"]["wildcard"]["query-last"]["secret"] = "sensitive"
        row = report["profiles"]["wildcard"]["scope/ab"]
        row.update(gateway="sensitive", request_id="sensitive", calls=1, status=200)
        issues = matrix.check(report)
        tsv = "\n".join(matrix.summary(report, issues))
        self.assertIn("explicit/query-last\tPENDING", tsv)
        self.assertIn("wildcard/scope/ab\tFAIL\t-\t200\t1\t-", tsv)
        errors = str(issues) + tsv
        self.assertIn("unexpected", errors)
        self.assertNotIn("private", errors)
        self.assertNotIn("sensitive", errors)


if __name__ == "__main__":
    unittest.main()
