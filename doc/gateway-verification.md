# Native release verification on API Gateway

Use this procedure for [#287](https://github.com/networknt/light-lambda-native/issues/287).
It covers REST API Lambda proxy integration with the version 1.0 event. If shipping
an HTTP API, qualify [payload 1.0](https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-develop-integrations-lambda.html)
separately and record its actual mapping and encoding behavior. Do not substitute
payload 2.0, a JVM run or a loopback smoke test for either deployment.

## Prepare each release candidate

Use Python 3.9+ from the checkout. Run these commands with a new, private output
directory outside the repository. Repeat for `2.x` with its own directory.

```sh
python3 tests/test_gateway_matrix.py
python3 tests/gateway_matrix.py init master ../gateway-master
```

This creates four byte fixtures and a blank `report.json`. Only `capture` sends
requests. No command provisions infrastructure, loads credentials or collects
backend logs. Keep all evidence local until reviewed.

1. Confirm the native adapter has migrated to the shared validator from
   [light-aws-lambda#218](https://github.com/networknt/light-aws-lambda/issues/218)
   and verify the actual resolved JAR. Set `validator_migrated` only after both checks.
   Record the full Git commit, numeric GraalVM version, exact published validator
   version (including timestamp and build for snapshots), and lowercase SHA-256
   sums of the validator JAR, GraalVM executable and deployed custom-runtime ZIP.
   Keep the resolved runtime dependency list from that build, including exact
   versions and JAR checksums. Hash that list for `dependencies_sha256`. Re-resolving
   a moving SNAPSHOT later cannot identify the build.
2. Deploy the ZIP to an isolated non-production stage with controlled HTTP and
   Lambda backends. Verify the deployed code digest matches the ZIP. Record the
   custom runtime, architecture, `REST` and `1.0`. Use synthetic data exclusively.
   Disable request/response tracing and raw event logging. Exclude credentials
   from audit fields. Keep only outcome flags, IDs, counts and synthetic payload
   hashes. Never store credential values or their hashes.
3. Deploy and test both profiles below. Save a redacted settings file for each
   and enter its SHA-256 in `deployment`. Include the stage deployment identifier,
   binary types, integration type, mapping templates, header overrides,
   compression, content handling, handler order, configured header **names**,
   route policies, audit settings and Lambda encoding flags. Capture differences
   between the two deployments. Disable caching and automatic retries.
4. Use a fresh gateway request UUID per observation. Correlate it to the native
   invocation and both backends using an independent synthetic correlation tag.
   Check both invocation counters after processing completes. `calls` is the sum,
   including retries. A missing receipt alone cannot establish zero calls.
   Set `intended_backend` only when the correct backend handled the request.

| Profile | REST binary media types |
| --- | --- |
| explicit | `application/json`, `application/octet-stream`, `image/webp` |
| wildcard | `*/*` |

[API Gateway uses the first Accept type for binary responses](https://docs.aws.amazon.com/apigateway/latest/developerguide/lambda-proxy-binary-media.html).
The explicit profile includes the first choice in the ordered case. Keep gateway
compression and body transformations off for byte comparisons. If a configuration
is unsupported, record the reason and leave the affected cases pending.

## Collect observations

Fill in observed values only. Use JSON booleans, integers and lowercase hex
digests. Successful fixtures return 200 and exactly one call. A rejection must
have zero calls. Preserve any deviations for review.

### Routed HTTP responses

Configure four GET routes under the fixture base URL. Return the exact bytes
from the generated files, without a newline or recompression, with the fields
below. Return the two separate `Set-Cookie` values from `COOKIES` in
[the checker](../tests/gateway_matrix.py), including the comma in the Expires date.

| Route | File | Content-Type | Content-Encoding | Accept |
| --- | --- | --- | --- | --- |
| response-text | text | text/plain | absent | text/plain |
| response-gzip | gzip | application/json | gzip | application/json |
| response-binary | binary | application/octet-stream | absent | application/octet-stream |
| response-ordered | binary | application/octet-stream | absent | image/webp, application/octet-stream |

```sh
python3 tests/gateway_matrix.py capture "$FIXTURE_HTTPS_BASE" > ../gateway-master/explicit-client.json
```

Use only the designated fixture stage, with no secrets in the URL. Repeat for
the wildcard deployment with a different output file. The client requests gzip
only for the gzip case and identity otherwise. It preserves separate fields,
hashes the raw response and does not follow redirects. Merge those four partial
rows into the corresponding profile. Independently record `backend_sha256` over
the bytes sent by the backend and confirm it received `X-Fixture` values
`one`, `two` in order. No Base64 text or second decode should be necessary.

### Routing and validation

- For `query-encoded`, use a repeated string parameter with wire values
  `%25`, `%2B`, `%26`. Compare the backend's decoded list to `%`, `+`, `&`
  in order. For the other query rows use a declared integer parameter with
  three values and one non-integer in the indicated position. Expect 400.
- Forward the `binary` fixture as DELETE with `application/octet-stream`
  declared in OpenAPI. Check the method and hash the actual received bytes.
- For every proxy method use the `json` file as `application/json`. Enable body
  sanitization as in `DeleteRoutingTest`. Verify Base64 flags on the incoming
  event and at the target function. Decode the function body exactly once and
  hash the sanitized UTF-8 bytes. The expected JSON is `{"name":"O\\'Brien"}`.
- Repeat with the `gzip` bytes, JSON type and gzip content encoding, isolating
  sanitizer and validator on separate routes. Require 415 and evidence of
  compressed Base64 JSON at the named handler. Gateway decompression or an
  earlier rejection leaves that handler unverified.
- For audit rows, send and return the indicated nonempty text, JSON or binary
  fixture over HTTP. Enable masking, requestBody, responseBody and statusCode,
  disable auditOnError and use no matching mask rule. Leave forced response
  encoding off. Record `base64-omitted` for `[base64 body omitted]` and
  `omitted` for `[body omitted]`. Expect the first marker for encoded bodies.
  Check the request flag at ingress and the response marker before gateway
  conversion. Compare text across profiles and note the loss of JSON detail
  wherever JSON arrives encoded.

### Credential evidence

Use the approved synthetic identity fixtures for the [issue checklist](https://github.com/networknt/light-lambda-native/issues/287).
The checker consumes redacted observations and never sends credentials.
The six groups refer to Authorization, X-Scope-Token, caller_id, the configured
API key and the two configured SWT headers. Use a route which verifies the
credential under observation. Record SWT secret presence separately for
[#245](https://github.com/networknt/light-lambda-native/issues/245).

- `single` records a valid credential. Label the gateway observation
  `identical-maps` wherever both event maps contain the same single value,
  otherwise `single`. Confirm one dispatch and no unverified value forwarded.
- `aa`, `ab` and `ba` identify identical repeats and the two conflicting
  orders. `mixed-` marks mixed header casing. Use `preserved` when ambiguity
  reached the handler (400), or `rejected` only for a confirmed gateway
  rejection (400 or 403). Check `unverified_forwarded` independently.
  `combined` and `dropped` require review even when the response is 400.
  Document a gateway control that enforces one value before normalization,
  then rerun the affected cases with evidence of its application.
- Record `present` or `absent` and compare to the documented forwarding policy
  for anonymous and skipped routes. Neither route demonstrates verification.

## Close out both runs

Remove only temporary test resources, including fixture data and logs, verify
removal and then set `cleanup` to true. Run the checker separately for each branch.

```sh
python3 tests/gateway_matrix.py check ../gateway-master/report.json > ../gateway-master/matrix.tsv
python3 tests/gateway_matrix.py check ../gateway-2.x/report.json > ../gateway-2.x/matrix.tsv
```

Check the exit status and stderr for **each** command. Missing metadata, cleanup,
duplicate IDs, unexpected fields and failed or pending cases produce a nonzero
exit. The TSV includes only selected observations. The checker cannot authenticate
operator entries or deployment provenance. Review both matrices against the
underlying receipts, dependency lists and settings. Attach the reviewed, redacted
matrices with build and deployment details to #287. Link outstanding failures
and required controls before release. Never attach raw events or logs.
