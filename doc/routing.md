# Routed request authorization and validation

The Lambda owns the caller checks for routed operations in the default chain. A request with a `service_id` header must pass the same enabled checks as a request going to the Lambda proxy. A successful HTTP route skips the proxy and continues through response middleware.

The relevant part of `handler.yml` runs in this order.

```yaml
    - specification
    - security
    - sanitizer
    - validator
    - token
    - router
```

The checks see the path after request transformation and before the router applies its URL rewrite. For example, if the router rewrites `/v1/pets` to `/Stage/v1/pets`, configure the Lambda operation and security policy for `/v1/pets`. The token handler adds outbound service credentials only after the caller checks succeed.

## Migrating existing configurations

1. Check the effective `handler.yml`, including custom chains and endpoint-specific execution lists. Move both `token` and `router` after the checks as shown above. A custom configuration can override the packaged order.
2. Add each routed path and method to the Lambda OpenAPI specification. Enable request validation and review validator skip prefixes. Supply required headers and request bodies. With specification checking enabled, an unknown path returns HTTP 404 before routing.
3. Enable caller security for protected routes. The sample `values.yml` sets `unified-security.enabled` to `false`. Configure `unified-security.pathPrefixAuths` and register and enable the corresponding authentication handlers. Review anonymous prefixes. Changing the chain order alone does not enable authentication.
4. Accept routing destinations only from a trusted mapping. Strip untrusted `service_id` values at ingress and set the destination from an approved route. Restrict reachable services and keep downstream authorization for the requested resource. Validating a path does not authorize arbitrary destinations.
5. Before rollout, verify that invalid credentials, invalid requests and unknown operations produce no downstream calls. Verify valid requests reach the intended service once and still receive response processing.

## Payloads and browser clients

The sample `values.yml` enables the sanitizer. Routed requests now pass through it before validation. The default JavaScript source encoder changes JSON string values and header values. For example, a backend reading the decoded JSON field receives `O\'Brien` for `O'Brien`. JSON serialization can also change whitespace. Check field length constraints, signatures and downstream expectations.

- In `values.yml`, use `sanitizer.bodyAttributesToIgnore` for JSON field names and `sanitizer.headerAttributesToIgnore` for header names. Ignore lists cannot select individual strings in a top-level array.
- Set `sanitizer.bodyEnabled: false` or `sanitizer.headerEnabled: false` to disable the corresponding encoding. Set `sanitizer.enabled: false` to disable both. These settings also affect non-routed requests using this sanitizer.
- When using a validator version that looks up the exact header spelling, normalize the header name to `Content-Type` at ingress. Otherwise non-JSON bodies with lowercase `content-type` can be parsed as JSON and rejected with HTTP 400.
- Local rejections stop the chain before `responseCors`. Browsers may hide the error body even for an allowed origin. If browser clients need these errors, configure CORS for error responses at the gateway using the same origin allowlist and test both allowed and denied origins.

## Request content encoding

Send routed JSON uncompressed. If a JSON request still carries a non-identity `Content-Encoding` when it reaches Lambda, the request stops with HTTP 415 (`ERR_UNSUPPORTED_CONTENT_ENCODING`) before token acquisition or forwarding. This applies to `application/json`, `+json` subtypes and the default when Content-Type is absent. API Gateway Base64 transport remains supported. The router does not decompress binary bodies. See [#265](https://github.com/networknt/light-lambda-native/issues/265).

### DELETE payloads

A DELETE with a body now sends that payload to the HTTP service. The router decodes Base64 transport bytes, including binary payloads. An optional body can still be omitted. With validation enabled, omitting a required body returns HTTP 400 before dispatch.

Body sanitization now includes DELETE JSON objects and arrays. The same field selection and escaping settings apply as for POST.

For POST, PUT, PATCH and DELETE, the proxy sanitizer and validator read Base64 JSON as UTF-8 and preserve Base64 transport for the function. Send uncompressed JSON. Unsupported content encodings on Base64 JSON return HTTP 415 when these checks run. Set an explicit non-JSON `Content-Type` such as `application/octet-stream` for binary bodies, including DELETE. A missing type defaults to JSON.
