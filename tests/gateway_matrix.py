"""Prepare #287 fixtures and check redacted, operator-supplied gateway observations."""

import argparse
import hashlib
import http.client
import json
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit
import uuid

TEXT = "café ✓".encode()
BINARY = bytes([0, 255, 42])
JSON = b"""{"name":"O'Brien"}"""
SANITIZED = b"""{"name":"O\\\\'Brien"}"""
# Freeze the entire gzip stream, including the timestamp and OS byte.
GZIP = bytes.fromhex("1f8b08000000000002ffab56ca4bcc4d55b252f257772aca4ccd53aa0500d9acd22212000000")
COOKIES = ("first=1; Path=/", "second=2; Expires=Wed, 21 Oct 2037 07:28:00 GMT; Path=/")
RESPONSES = {
    # body, Content-Type, Content-Encoding, Accept
    "text": (TEXT, "text/plain", None, "text/plain"),
    "gzip": (GZIP, "application/json", "gzip", "application/json"),
    "binary": (BINARY, "application/octet-stream", None, "application/octet-stream"),
    "ordered": (BINARY, "application/octet-stream", None, "image/webp, application/octet-stream"),
}
PROFILES = ("explicit", "wildcard")
BRANCHES = ("master", "2.x")
BUILD = ("commit", "zip_sha256", "native_sha256", "dependencies_sha256",
         "validator_version", "validator_sha256", "graalvm_version", "validator_migrated")
DEPLOYMENT = ("runtime", "architecture", "api", "payload", "explicit_settings_sha256",
              "wildcard_settings_sha256", "deployed_zip_matches")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def cases(profile):
    """Return expected observations. The blank report never supplies these for the operator."""
    ok = dict(status=200, calls=1, intended_backend=True)
    reject = dict(status=400, calls=0)
    rows = {}
    for header in ("authorization", "scope", "caller", "api-key", "swt-id", "swt-secret"):
        rows[header + "/single"] = dict(ok, gateway="single", unverified_forwarded=False)
        for case in ("aa", "ab", "ba", "mixed-aa", "mixed-ab", "mixed-ba"):
            rows[header + "/" + case] = dict(reject, gateway="preserved", unverified_forwarded=False)
    for route in ("anonymous", "skipped"):
        rows[route] = dict(ok, policy_matches=True, credentials_observed="absent")
    rows["query-encoded"] = dict(ok, values_match=True)
    for position in ("first", "middle", "last"):
        rows["query-" + position] = reject
    for name, (body, media, encoding, _) in RESPONSES.items():
        rows["response-" + name] = dict(ok, backend_sha256=digest(body), client_sha256=digest(body),
                                        content_type=media, content_encoding=encoding or "absent",
                                        cookies_separate=True, repeated_headers_match=True)
    rows["binary-DELETE"] = dict(ok, backend_sha256=digest(BINARY), method="DELETE")
    for method in ("POST", "PUT", "PATCH", "DELETE"):
        rows["proxy-" + method] = dict(ok, method=method, event_base64=True, proxy_base64=True,
                                       backend_sha256=digest(SANITIZED))
        for handler in ("validator", "sanitizer"):
            rows[f"{handler}-gzip-{method}"] = dict(status=415, calls=0, event_base64=True,
                                                    gzip_at_handler=True)
    for kind in ("text", "json", "binary"):
        encoded = kind != "text" or profile == "wildcard"
        rows["audit-" + kind] = dict(ok, event_base64=encoded,
                                     request_audit="base64-omitted" if encoded else "omitted",
                                     response_audit="base64-omitted" if kind == "binary" else "omitted")
    return rows


def template(branch):
    profiles = {}
    for profile in PROFILES:
        profiles[profile] = {name: dict.fromkeys(["request_id", *expected])
                             for name, expected in cases(profile).items()}
    return dict(branch=branch, build=dict.fromkeys(BUILD), deployment=dict.fromkeys(DEPLOYMENT),
                cleanup=None, profiles=profiles)


def wire(headers, body):
    """Compare raw HTTP fields before any cookie merging or gzip decoding."""
    def values(name):
        return [v for k, v in headers if k.lower() == name]

    types = values("content-type")
    encodings = values("content-encoding")
    media = types[0] if len(types) == 1 else None
    if media not in {item[1] for item in RESPONSES.values()}:
        media = "unexpected"
    encoding = "absent" if not encodings else "unexpected"
    if encodings == ["gzip"]:
        encoding = "gzip"
    return dict(client_sha256=digest(body), content_type=media, content_encoding=encoding,
                cookies_separate=sorted(values("set-cookie")) == sorted(COOKIES))


def capture(url):
    """Read four synthetic responses from an explicitly supplied fixture stage."""
    base = urlsplit(url)
    if (base.scheme != "https" or not base.hostname or base.username is not None
            or base.query or base.fragment):
        raise ValueError
    for name, (_, _, encoding, accept) in RESPONSES.items():
        connection = http.client.HTTPSConnection(base.hostname, base.port, timeout=15)
        try:
            connection.putrequest("GET", base.path.rstrip("/") + "/response-" + name,
                                  skip_accept_encoding=True)
            connection.putheader("Accept", accept)
            connection.putheader("Accept-Encoding", encoding or "identity")
            connection.putheader("X-Fixture", "one")
            connection.putheader("X-Fixture", "two")
            connection.endheaders()
            response = connection.getresponse()
            body = response.read(65537)
            if len(body) > 65536:
                raise ValueError("Unexpected fixture size")
            # A bounded read can return a short body at EOF without raising IncompleteRead.
            declared = response.getheader("Content-Length")
            if declared is not None and (not re.fullmatch(r"[0-9]+", declared.strip())
                                         or int(declared) != len(body)):
                raise ValueError("Incomplete fixture response or invalid Content-Length")
            row = wire(response.getheaders(), body)
            request_id = response.getheader("x-amzn-requestid")
            row.update(status=response.status, request_id=request_id if valid_id(request_id) else None)
            yield "response-" + name, row
        finally:
            connection.close()


def valid_id(value):
    if not isinstance(value, str):
        return False
    try:
        parsed = uuid.UUID(value)
    except ValueError:
        return False
    return parsed.int != 0 and value.lower() in (str(parsed), parsed.hex)


def mismatches(row, expected):
    # Reject additional fields, including any accidental raw headers, without echoing them.
    errors = []
    if row.keys() - expected.keys() - {"request_id"}:
        errors.append("unexpected field")
    if not valid_id(row.get("request_id")):
        errors.append("request_id")
    allowed = dict(expected)
    if expected.get("gateway") == "preserved" and row.get("gateway") == "rejected":
        allowed.update(gateway="rejected")
        if row.get("status") == 403:
            allowed.update(status=403)
    if expected.get("gateway") == "single" and row.get("gateway") == "identical-maps":
        allowed.update(gateway="identical-maps")
    if "credentials_observed" in expected and row.get("credentials_observed") == "present":
        allowed.update(credentials_observed="present")
    for key, value in allowed.items():
        if type(row.get(key)) is not type(value) or row[key] != value:
            errors.append(key)
    return errors


def check(report):
    """List failed or missing fields by known case name, never untrusted values."""
    errors = {}
    if report.keys() != {"branch", "build", "deployment", "cleanup", "profiles"} or report.get("branch") not in BRANCHES:
        errors["report"] = ["unexpected or missing fields"]
    build, deployment = report["build"], report["deployment"]
    for name, data, fields in (("build", build, BUILD), ("deployment", deployment, DEPLOYMENT)):
        if data.keys() != set(fields) or any(
                not re.fullmatch("[0-9a-f]{64}", data.get(k) or "") for k in fields if k.endswith("_sha256")):
            errors[name] = ["missing or invalid metadata"]
    if (not re.fullmatch("[0-9a-f]{40}", build.get("commit") or "")
            or not re.fullmatch(r"\d+(?:\.\d+)+([.+-][\w.-]+)?", build.get("graalvm_version") or "")
            or not re.fullmatch(r"\d+\.\d+\.\d+(-\d{8}\.\d{6}-\d+)?", build.get("validator_version") or "")
            or build.get("validator_migrated") is not True):
        errors["build"] = ["check release candidate and validator migration"]
    if (deployment.get("runtime") not in ("provided.al2", "provided.al2023")
            or deployment.get("architecture") not in ("arm64", "x86_64")
            or deployment.get("api") != "REST" or deployment.get("payload") != "1.0"
            or deployment.get("deployed_zip_matches") is not True
            or deployment.get("explicit_settings_sha256") == deployment.get("wildcard_settings_sha256")):
        errors["deployment"] = ["check runtime, API, profiles and deployed ZIP"]
    if report.get("cleanup") is not True:
        errors["cleanup"] = ["pending"]
    if report["profiles"].keys() != set(PROFILES):
        errors["profiles"] = ["unexpected or missing profile"]
    ids = set()
    for profile in PROFILES:
        rows = report["profiles"].get(profile, {})
        expected = cases(profile)
        if rows.keys() - expected.keys():
            errors[profile] = ["unexpected case"]
        for name, values in expected.items():
            row = rows.get(name, {})
            failures = mismatches(row, values)
            request_id = row.get("request_id")
            if valid_id(request_id):
                normalized = uuid.UUID(request_id)
                if normalized in ids:
                    failures.append("duplicate request_id")
                ids.add(normalized)
            if failures:
                errors[profile + "/" + name] = failures
    return errors


def unique_fields(pairs):
    data = dict(pairs)
    if len(data) != len(pairs):
        raise ValueError("Duplicate JSON field")
    return data


def summary(report, errors):
    """Emit only known case names and bounded evidence fields, even for failed runs."""
    yield "case\tresult\trequest_id\tstatus\tcalls\tgateway\tbackend_sha256\tclient_sha256\tcheck"
    for profile in PROFILES:
        rows = report["profiles"].get(profile, {})
        for name, expected in cases(profile).items():
            key = profile + "/" + name
            row = rows.get(name, {})
            reasons = errors.get(key, [])
            result = "PASS" if not reasons else "PENDING" if all(v is None for v in row.values()) else "FAIL"
            fields = [key, result, row["request_id"] if valid_id(row.get("request_id")) else "-"]
            for field in ("status", "calls"):
                value = row.get(field)
                fields.append(str(value) if type(value) is int and 0 <= value < 100000 else "-")
            gateway = row.get("gateway")
            fields.append(gateway if gateway in ("single", "identical-maps", "preserved",
                                                  "rejected", "combined", "dropped") else "-")
            for field in ("backend_sha256", "client_sha256"):
                value = row.get(field) if field in expected else None
                fields.append(value if isinstance(value, str) and re.fullmatch("[0-9a-f]{64}", value) else "-")
            yield "\t".join([*fields, ", ".join(reasons)])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    init = commands.add_parser("init")
    init.add_argument("branch", choices=BRANCHES)
    init.add_argument("directory", type=Path)
    commands.add_parser("capture").add_argument("fixture_url")
    commands.add_parser("check").add_argument("report", type=Path)
    args = parser.parse_args()
    if args.command == "init":
        args.directory.mkdir()
        for name, data in (("text", TEXT), ("binary", BINARY), ("json", JSON), ("gzip", GZIP)):
            (args.directory / name).write_bytes(data)
        (args.directory / "report.json").write_text(json.dumps(template(args.branch), indent=2) + "\n")
    elif args.command == "capture":
        print(json.dumps(dict(capture(args.fixture_url)), indent=2))
    else:
        report = json.loads(args.report.read_text(), object_pairs_hook=unique_fields)
        errors = check(report)
        for section, problems in errors.items():
            if "/" not in section:
                print(section, "CHECK", ", ".join(problems), file=sys.stderr)
        for line in summary(report, errors):
            print(line)
        return int(bool(errors))
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, TypeError, AttributeError, http.client.HTTPException):
        sys.exit("Invalid input or fixture connection failed. Check the report, directory or URL.")
