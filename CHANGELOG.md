# Change Log

## Unreleased

### Upgrade warning for routed requests ([#223](https://github.com/networknt/light-lambda-native/issues/223))

The default request chain now runs the configured OpenAPI and caller security checks before adding service credentials or routing HTTP requests. Previously accepted routes can now fail locally. Before upgrading, register routed operations in the Lambda specification, configure caller policies and move both `token` and `router` after `validator` in custom chains. The sample sanitizer now JavaScript-escapes routed JSON strings and headers before validation. JSON arrays can contain scalar and nested values. Local rejections skip response CORS middleware. See the [routing migration guide](doc/routing.md) for encoding controls, header casing and browser error handling.

### Routed JSON request encoding ([#265](https://github.com/networknt/light-lambda-native/issues/265))

Send routed JSON without compression. Unsupported Content-Encoding now returns HTTP 415 (`ERR_UNSUPPORTED_CONTENT_ENCODING`) before service credentials or forwarding. A matching request rule that reads the body can trigger this rejection before audit and authentication. API Gateway Base64 transport is still supported.

### Request bodies ([#273](https://github.com/networknt/light-lambda-native/issues/273))

HTTP services now receive supplied DELETE payloads. Body sanitization includes DELETE. Proxy POST, PUT, PATCH and DELETE requests now undergo JSON sanitization and validation even with Base64 transport. Functions receive the sanitized payload in the original encoding. Specify a non-JSON Content-Type for binary bodies and send JSON without compression to avoid HTTP 415.

### Transformer rule responses ([#220](https://github.com/networknt/light-lambda-native/issues/220))

- Request and response validation rules can return a raw `errorMessage` with an integer `statusCode` from 400 through 599 and an optional `contentType`. A serialized error `Status` takes precedence when its HTTP status is also 400–599. Its original JSON is preserved unless a custom `StatusSerializer` is configured. If neither format supplies a valid error, the chain stops with HTTP 500 (`ERR14004`).
- Direct request replies now honor `contentType`. Both direct replies and raw errors default to `application/json`.

### Repeated headers ([#272](https://github.com/networknt/light-lambda-native/issues/272), [#277](https://github.com/networknt/light-lambda-native/issues/277))

The router forwards repeated request headers in order and returns multi-value response headers, including separate cookies. Header sanitization now covers both maps. Send each credential header once. Repeated or inconsistent security headers return HTTP 400. OpenAPI checks include inherited query parameters and repeated values.

### API Gateway headers and query parameters ([#215](https://github.com/networknt/light-lambda-native/issues/215))

- Request and response rules, transformers, CORS, correlation IDs and client tokens now keep header writes consistent across both maps. An update replaces all case variants with one spelling and value. A null update removes the header. Absent multi-value header maps stay unset. Missing request or response sections in `header.yml` no longer prevent path rules from running.
- `responseCors` now sets `Access-Control-Allow-Origin` from the request’s `Origin` even when the backend returns no headers. In custom chains, run `requestCors` first to reject disallowed origins. On its own, `responseCors` echoes any supplied origin.
- A replacement `queryString` preserves repeated values when a rule returns the existing scalar value. To keep just one copy of `"2"`, return `["2"]`. Changed values replace the originals, and omitted names or empty arrays remove the parameter.
- JSON arrays supply ordered query values, creating a multi-value query map if needed. The single-value map receives the last array element. Route variables exposed to rules for compatibility are excluded from the multi-value map unless also supplied in the query.
- **Custom middleware:** the single-map helpers `HeaderMiddleware.removeHeaders`, `HeaderMiddleware.updateHeaders` and the two-argument `AbstractTransformerMiddleware.applyHeaders` remain available to direct callers. The built-in execution paths now use the dual-map helpers. Subclasses that relied on overrides of the single-map methods should apply their custom logic to both maps in `execute`.

### Upgrade warning for unified security

Check each protected prefix in `unified-security.yml`. Register its authentication handlers in `handler.yml` and enable them in their own configurations. Unified security now rejects requests when the first matching prefix disallows the supplied scheme, has no supported scheme, or requires a missing or disabled handler. List deliberately public paths in `anonymousPrefixes`. See [#227](https://github.com/networknt/light-lambda-native/issues/227).

- Request paths that contain a `.` or `..` segment are rejected with HTTP 400 (`ERR10099`), including encoded forms and segments with path parameters. Previously, such a path could match one rule here and reach a path with a different rule on the backend. Names that only contain dots, such as `/.well-known` and `/file.txt`, are not affected.
- Anonymous prefixes now match whole path segments. `/health` allows `/health` and `/health/live`, but `/healthcare` needs its own rule. Empty entries no longer make every path anonymous. A trailing slash still matches descendants, and `/` still permits every path.
- Each path that requires an API key through unified security needs a matching entry in `apikey.yml`. The standalone API key handler still skips unconfigured paths.
- Only verified claims reach the backend in headers named by `security.passThroughClaims`. The middleware removes client-supplied values before authentication, except when SWT needs the same header for its client ID or secret. In that case it keeps the credential through primary and optional scope-token verification, then removes it before writing claims. If the claim is missing, the header stays absent.
- **Startup fails if an enabled policy sets `hmacProfile`**, because HMAC isn't supported here. Previously, the setting was ignored and requests were accepted without the signature.

The standalone JWT and SWT handlers also remove client-supplied claim headers on skipped requests. They now reject dot segments with HTTP 400 (`ERR10099`) before checking `skipPathPrefixes` or verifying tokens. See [#230](https://github.com/networknt/light-lambda-native/issues/230) and [#246](https://github.com/networknt/light-lambda-native/issues/246).

Standalone SWT and unified security strip incoming credentials named by `security.swtClientIdHeader` and `security.swtClientSecretHeader` before forwarding requests. This includes skipped and anonymous paths and requests authenticated with other schemes. Configure downstream gateways that relied on these credentials to supply their own. See [#245](https://github.com/networknt/light-lambda-native/issues/245).

When using a partial `security.yml`, omitted or blank SWT client header names default independently to `swt-client` and `swt-secret`. Explicitly configured custom header names are preserved. See [#302](https://github.com/networknt/light-lambda-native/issues/302).

```yaml
swtClientIdHeader: swt-client
swtClientSecretHeader: swt-secret
```

### Upgrade warning for duplicate routes

Check `handler.yml` and sourced endpoints before upgrading. HTTP methods now match regardless of case, so a route configured with `GET` can take over requests that previously used the default chain. If the same path appears under both `GET` and `get`, **startup fails when the later path lacks a leading slash**. When the later path starts with `/`, startup logs a warning and keeps the first chain. Consolidate duplicates and keep all required handlers in the surviving chain. See [#201](https://github.com/networknt/light-lambda-native/issues/201).

### Upgrade warning for handler exceptions and direct replies

Before upgrading, search production logs for `Exception in handler:` and fix any handlers that throw. An unhandled exception now stops the chain and returns HTTP 500 (`ERR14004`), replacing any pending backend response. See [#214](https://github.com/networknt/light-lambda-native/issues/214).

Custom response handlers must return `Phase.RESPONSE` from `LambdaHandler.phase()` to run after a direct reply, including a successful CORS preflight. The default request phase is skipped.

### Base64 bodies in transformer rules

Request and response rules receive Base64-encoded text as decoded UTF-8. Return plain text for body replacements. The transformer clears the encoding flag on replacement and preserves untouched events. Remove manual Base64 conversion from text rules and exclude binary payloads from text transformations.

For [routed responses](https://github.com/networknt/light-lambda-native/issues/265), configure REST API Gateway binary media types for compressed or invalid UTF-8 bodies. Response-body audits record only an omission marker for Base64 bodies. Rules receive `responseBodyBase64` instead of `responseBody` for these responses. Each matching rule must reject the response or explicitly return `acceptOpaqueResponse: true`. Otherwise the chain fails with `ERR14004`. Text replacements are unsupported for opaque responses.

### Upgrade warning for rate limits

When limiting by client or user, place `limit` after the security handler that populates the identity. A missing identity returns HTTP 400 (`ERR10073`). All configured time windows now apply, including daily quotas. Paths without a server prefix override share the default server quota.

An enabled rate limiter now fails at startup if a configured resolver cannot be constructed. Use a resolver implementing the Lambda `KeyResolver` interface. The standard address, client and user defaults select the corresponding Lambda implementations.

### Upgrade warning for transformer rules

HTTP methods in `rule.endpointRules` now match regardless of case. Previously skipped request validation and response transformations may start running. Check for duplicate keys that differ only in method case and for overlapping path prefixes. The first matching entry wins, so a previously skipped `/v1@POST` above `/v1/pets@post` can now prevent pet validation from running. List the most specific path first. Keys missing `@method` are skipped and logged as errors when the rule set is first used. See [#208](https://github.com/networknt/light-lambda-native/issues/208).

On paths configured for response transformation, a missing `RuleExecutor` now replaces the backend response with `ERR11406` and stops the chain. Check the executor binding in `service.yml` before upgrading.

Before upgrading, search production logs for exceptions from `RequestTransformerMiddleware` and `ResponseTransformerMiddleware`. Fix any failing rules. A thrown rule exception now returns HTTP 500 even if the backend has already returned a successful response.

### Upgrade warning for credential exposure

Earlier versions could log tokens, API keys and client secrets. The bundled `logback.xml` enabled trace logging by default. If you used that configuration or enabled debug or trace logging for `com.networknt` in a custom configuration, restrict access to affected logs or delete them in line with your retention policy. Rotate any exposed long-lived credentials. See [#234](https://github.com/networknt/light-lambda-native/issues/234).

### Fixed

- With body masking enabled, audit logs use `[body omitted]` for missing or unsupported media types, failed masking and unchanged bodies. JSON including `+json`, text and application/xml are recognized case-insensitively. Before upgrading, test the requestBody and responseBody mask rules against representative payloads. Even when no field matches, the audit record retains only the omission marker. An unsupported matched value also omits the entire body, even if another field was masked. See [#276](https://github.com/networknt/light-lambda-native/issues/276).

- The router filters a fixed set of transport headers. Names in Connection no longer suppress application headers.
- Audit records use `[base64 body omitted]` for nonempty Base64 request and response bodies. Ignore empty entries in response Content-Encoding when deciding whether to return text.

- HTTP routing lets the JDK client set restricted headers such as Host and Content-Length, strips hop-by-hop headers and accepts bodyless POST, PUT and PATCH when permitted. With body validation enabled, a missing required body returns HTTP 400 (`ERR11014`). See [#225](https://github.com/networknt/light-lambda-native/issues/225).

- Packaged JVM and native configurations now register the request and response CORS handlers, both header handlers and the cache handler. CORS is enabled by default with no allowed origins. Set `cors.allowedOrigins` in `values.yml` before upgrading if clients send an `Origin` header. Otherwise the CORS handler rejects those requests with HTTP 403 (`ERR10092`). The packaged configuration no longer routes cache inspection requests. If you need this feature, explicitly configure the cache route behind authenticated, authorized administrative access. Review custom handler files before upgrading.

- Auditing `responseBody` now reads the finalized response without interrupting delivery, including responses without headers.

- Metrics diagnostics omit audit maps and tag values. Lambda client failures log the exception types in the cause chain without their messages.

- Lambda proxy calls now return HTTP 502 with `ERR10086` for invocation failures, function errors and invalid backend responses, including a missing status code. Unknown routes retain HTTP 400. Logs identify the function and include the AWS request ID for function errors when available. See [#240](https://github.com/networknt/light-lambda-native/issues/240).

- Lambda invocation failures log the underlying exception type and, for AWS service errors, the error code and HTTP status. DynamoDB cache updates omit cached values. See [#237](https://github.com/networknt/light-lambda-native/issues/237).
- A scope token with an unknown signing key now returns `ERR10003` (invalid scope token) instead of `ERR10000` (invalid authorization token). See [#234](https://github.com/networknt/light-lambda-native/issues/234).

- The bundled Logback configuration now defaults to INFO for `com.networknt`. Lambda entry points, routing and proxy diagnostics omit request and response payloads and headers. Audit traces omit header values. JWT failures report the token role and numeric validation codes where available. See [#234](https://github.com/networknt/light-lambda-native/issues/234).

- JWT, SWT and client credentials middleware keep request headers, tokens, claims and client secrets out of diagnostic logs. Scope token verification failures return a fixed error description. See [#234](https://github.com/networknt/light-lambda-native/issues/234).

- JWT and SWT pass-through headers come only from verified claims. Client-supplied copies are removed from both header maps even when a claim is missing.
- Default address, client and user limits retain counters across requests for each key. Disabled limiters skip resolver initialization.
- Routed responses skip the remaining request handlers and Lambda proxy while retaining response processing.
- Missing request headers are initialized to an empty, mutable map. The Akamai rate limiter reads the client address from the request.
- JWT and SWT verification skips absent pass-through claims and no longer takes fixed-length token substrings for logging.
- Security handlers treat absent request headers as missing credentials. Unified security returns `ERR10002` when a protected route requires an authorization token.
- Successful CORS preflight replies skip the backend and still run audit and response handlers.
- Transformers apply changes in rule order, continue after nonmatching rules and stop on validation errors.
- Header updates handle missing headers and replace names regardless of case.
- Direct replies skip the backend while preserving audit and response handling.
- Response rules now receive response headers. See [#210](https://github.com/networknt/light-lambda-native/issues/210).
- Unified security recognizes Basic authentication and header rules match header names under Turkish locales. See [#209](https://github.com/networknt/light-lambda-native/issues/209).
- Transformers skip missing or empty rule lists when an endpoint defines only request or only response rules. See [#211](https://github.com/networknt/light-lambda-native/issues/211).
- Routes with path variables no longer throw a `NullPointerException` when API Gateway omits the query string or path parameter map.
- HTTP method lookups use locale-independent case conversion, so `OPTIONS` matches OpenAPI operations and transformation rules under Turkish locales. See [#204](https://github.com/networknt/light-lambda-native/issues/204).

## [2.5.1](https://github.com/networknt/light-lambda-native/tree/2.5.1) (2026-11-21)

**Commits:**

- upgrade to version 2.5.1 before release in 2.x branch ([422472d](https://github.com/networknt/light-lambda-native/commit/422472d15e7febe1bd8c463e7b682d023ebcc1cd)) (by Steve Hu)
- upgrade logback to 1.6.8 from 1.6.7 ([77d2fb8](https://github.com/networknt/light-lambda-native/commit/77d2fb8819245e2b72be7a87d89b4566a491b16e)) (by Steve Hu)
- upgrade lambda-awssdk to 2.59.5 from 2.57.8 ([5b7d0b8](https://github.com/networknt/light-lambda-native/commit/5b7d0b8319d394de4fc1b73d9b82f737cc0e145f)) (by Steve Hu)
- upgrade logback to 1.6.7 from 1.6.6 ([d8e0da0](https://github.com/networknt/light-lambda-native/commit/d8e0da02c6a4ed5537fa561c867b0b5d847f489f)) (by Steve Hu)
- upgrade exec-maven to 3.7.0 from 3.6.4 ([7534c43](https://github.com/networknt/light-lambda-native/commit/7534c4303bcc4764360081f8812ed7a77344de43)) (by Steve Hu)
- upgrade maven-compiler to 3.16.0 from 3.8.1 ([71ea919](https://github.com/networknt/light-lambda-native/commit/71ea9192c89a217c8e6267917123551cd1e35cac)) (by Steve Hu)
- upgrade maven-surefire to 3.6.1 from 3.6.0 ([61c954e](https://github.com/networknt/light-lambda-native/commit/61c954e0db2c2fb693a10a76373ee3ed6b53de71)) (by Steve Hu)
- upgrade to version 2.5.1-SNAPSHOT after release in 2.x branch ([02acce4](https://github.com/networknt/light-lambda-native/commit/02acce402a78cec214583f54ea38b952762fb40a)) (by Steve Hu)

## [2.5.0](https://github.com/networknt/light-lambda-native/tree/2.5.0) (2026-11-04)

**Commits:**

- upgrade to version 2.5.0 before release in 2.x branch ([865c988](https://github.com/networknt/light-lambda-native/commit/865c9888b1fa4548bf29b6ec6571f7f4dfa8cb0c)) (by Steve Hu)
- upgrade to version 2.5.0-SNAPSHOT after release in 2.x branch ([6a235db](https://github.com/networknt/light-lambda-native/commit/6a235db39f87b061da57671468d364c0dbe6a4f2)) (by Steve Hu)
- upgrade lambda-awssdk to 2.57.8 from 2.55.13 ([bcbbd8d](https://github.com/networknt/light-lambda-native/commit/bcbbd8db3ba92959c2e0f6c6d93ff60d2eafce73)) (by Steve Hu)
- upgrade lambda-core to 1.4.1 from 1.4.0 ([1881ba2](https://github.com/networknt/light-lambda-native/commit/1881ba2001e8d6ef59bc3a76d12ac80e15976b52)) (by Steve Hu)
- upgrade encoder to 1.6.0 from 1.5.0 ([8969e6c](https://github.com/networknt/light-lambda-native/commit/8969e6c4da184ca303645a709028065aeef33a29)) (by Steve Hu)
- upgrade jackson to 2.22.4 from 2.22.3 ([9fad8e5](https://github.com/networknt/light-lambda-native/commit/9fad8e599a6f6eaa622f2b521d7422b76e39cad5)) (by Steve Hu)
- upgrade logback to 1.6.6 from 1.6.5 ([abaa8f0](https://github.com/networknt/light-lambda-native/commit/abaa8f05efea2113624957e53cdc62203bf6ddf7)) (by Steve Hu)
- Supply explicit passwords for encrypted Lambda test fixtures (#195) ([4ffd747](https://github.com/networknt/light-lambda-native/commit/4ffd7470d522799ef0c37f6ff2a520e285e412de)) (by Steve Hu)
- \[2.x\] Harden Basic Auth credential buffers and verify A25 privacy (#193) ([1196b01](https://github.com/networknt/light-lambda-native/commit/1196b014492cf03b2e97c1e55c220ec0af4b0fec)) (by Steve Hu)
- upgrade to version 2.4.2-SNAPSHOT after release in master branch ([785235d](https://github.com/networknt/light-lambda-native/commit/785235d5324697958a573cfa6ad6e664615e19ab)) (by Steve Hu)

## [2.4.1](https://github.com/networknt/light-lambda-native/tree/2.4.1) (2026-10-11)

**Commits:**

- upgrade to version 2.4.1 before release in master branch ([057ff51](https://github.com/networknt/light-lambda-native/commit/057ff51fa8bfb8a2e4b141efe0c966ecce6deed4)) (by Steve Hu)
- upgrade lambda-awssdk to 2.55.13 from 2.55.12 ([c7c5413](https://github.com/networknt/light-lambda-native/commit/c7c5413a77c18c537a9a3baa24a44557c96721ae)) (by Steve Hu)
- upgrade exec-maven to 3.6.4 from 1.6.0 ([285cbd1](https://github.com/networknt/light-lambda-native/commit/285cbd1c1be27c1d77cdad42e7bcee9c8ae4def9)) (by Steve Hu)
- upgrade maven-gpg to 3.2.8 from 3.2.7 ([1556b76](https://github.com/networknt/light-lambda-native/commit/1556b761c95fca9ef40d7b0a27affc52e5b1b72c)) (by Steve Hu)
- upgrade maven-source to 3.4.0 ([69e5b7b](https://github.com/networknt/light-lambda-native/commit/69e5b7b508cece334fea1cac50de545291a90a52)) (by Steve Hu)
- build: upgrade JUnit to 6.1.3 ([99cb7d3](https://github.com/networknt/light-lambda-native/commit/99cb7d3e61a4e370aba140be11aa43379a3a4d7e)) (by Steve Hu)
- upgrade logback to 1.6.5 from 1.6.3 ([dfa1c5d](https://github.com/networknt/light-lambda-native/commit/dfa1c5d7ab614dada869c5598600da489a4e41b4)) (by Steve Hu)
- upgrade json-schema-validator to 2.0.8 from 2.0.7 ([790d364](https://github.com/networknt/light-lambda-native/commit/790d364813c41370354beb7f03734bb08e85215a)) (by Steve Hu)
- upgrade http-client with project version ([00e5db5](https://github.com/networknt/light-lambda-native/commit/00e5db5bd5f6739a9f5bb1a41722a13e81dc477e)) (by Steve Hu)
- upgrade lambda to 2.55.12 from 2.51.3 ([e18253d](https://github.com/networknt/light-lambda-native/commit/e18253dd6007ddf043ff7add793688a53de0dafe)) (by Steve Hu)
- upgrade encoder to 1.5.0 from 1.3.1 ([cbc6593](https://github.com/networknt/light-lambda-native/commit/cbc6593f6bc8c77d668242849836bfb89ae6d661)) (by Steve Hu)
- fixes #188 remove the json-smart from the dependencyManagement ([b3c0857](https://github.com/networknt/light-lambda-native/commit/b3c085722e488673536e8af11010766e46f5d6bc)) (by Steve Hu)
- upgrade to version 2.4.1-SNAPSHOT after release in master branch ([f9daaa1](https://github.com/networknt/light-lambda-native/commit/f9daaa156be3b4feb3b96ffedb40e0a9a7c6077a)) (by Steve Hu)

## [2.4.0](https://github.com/networknt/light-lambda-native/tree/2.4.0) (2026-10-07)

**Commits:**

- upgrade to version 2.4.0 before release in master branch ([b59d5c7](https://github.com/networknt/light-lambda-native/commit/b59d5c709fe1a6cd73fcdeaf745b063b0e834b55)) (by Steve Hu)
- fixes #186 remove gradle build ([5ed5445](https://github.com/networknt/light-lambda-native/commit/5ed5445bb5743614d187c21dcef08d57c55a40d2)) (by Steve Hu)
- fixes #185 address copilot findings ([657b944](https://github.com/networknt/light-lambda-native/commit/657b9442935b0cb7d8d1cc59605b7dd75e00fb03)) (by Steve Hu)
- fixes #185 review findings ([404c006](https://github.com/networknt/light-lambda-native/commit/404c00617b59dbd426cd2a6bfd19d15e05b6a06d)) (by Steve Hu)
- upgrade maven-javadoc to 3.12.0 from 3.4.1 ([152c9ba](https://github.com/networknt/light-lambda-native/commit/152c9bab6619fc7b6a381641539b093c8ddebf6e)) (by Steve Hu)
- upgrade slf4j to 2.0.20 from 2.0.19 ([6376920](https://github.com/networknt/light-lambda-native/commit/63769202cc5c34432d1b896a96904cd8901c6c90)) (by Steve Hu)
- upgrade jose4j to 0.9.7 from 0.9.6 ([8be1761](https://github.com/networknt/light-lambda-native/commit/8be176180d97f69f171d2bc26d9dda5c7b9d5629)) (by Steve Hu)
- upgrade jackson to 2.22.3 from 2.22.1 ([3c38a60](https://github.com/networknt/light-lambda-native/commit/3c38a6040d78a540855fc9286751e86d25f7bd27)) (by Steve Hu)
- upgrade to version 2.3.8-SNAPSHOT after release in master branch ([3444464](https://github.com/networknt/light-lambda-native/commit/34444646dc956dd0ca7bb633fbc13affde83ed07)) (by Steve Hu)
- upgrade slf4j to 2.0.19 from 2.0.17 ([67af1f6](https://github.com/networknt/light-lambda-native/commit/67af1f6ef284671ef77dbd29683ddecd4856a082)) (by Steve Hu)
- Reject empty Basic auth passwords in BasicAuthMiddleware ([5b915c7](https://github.com/networknt/light-lambda-native/commit/5b915c7aa60caaa68a755f934d200313d1aade49)) (by Steve Hu)
- upgrade logback to 1.6.3 from 1.5.37 ([f8e4fb5](https://github.com/networknt/light-lambda-native/commit/f8e4fb5fd3f3c8f35045d3a476012f46147d88fc)) (by Steve Hu)
- udate ci checkout version ([4a99b08](https://github.com/networknt/light-lambda-native/commit/4a99b088a321deea1232b1e33ea3c5b003828414)) (by Steve Hu)
- upgrade central-publishing-maven to 0.11.0 from 0.7.0 ([a7461f6](https://github.com/networknt/light-lambda-native/commit/a7461f6fdf56f4de4dde0ae60e038a82f2af6d23)) (by Steve Hu)
- fixes #184 Safely publish the graphql ValidatorConfig cached singleton ([15aab4c](https://github.com/networknt/light-lambda-native/commit/15aab4c6c89fe2afa5f6fc655ccab42cb4c283b1)) (by Steve Hu)
- update json-schema-validator version to 2.0.7 ([d615727](https://github.com/networknt/light-lambda-native/commit/d615727d831da0aad805fd3910cb22506fec3ce2)) (by Steve Hu)
- update json-schema-validator version to 2.0.5 ([60d4a8f](https://github.com/networknt/light-lambda-native/commit/60d4a8fb5a854245dcfaec06def316dc61a578cc)) (by Steve Hu)
- upgrade to version 2.3.8-SNAPSHOT after release in master branch ([af21344](https://github.com/networknt/light-lambda-native/commit/af21344e1bf9c4ea5d239a414fbd7b1814d4cd69)) (by Steve Hu)

## [2.3.7](https://github.com/networknt/light-lambda-native/tree/2.3.7) (2026-08-12)


**Merged pull requests:**


## [2.3.6](https://github.com/networknt/light-lambda-native/tree/2.3.6) (2026-08-05)


**Merged pull requests:**


## [2.3.5](https://github.com/networknt/light-lambda-native/tree/2.3.5) (2026-07-29)


**Merged pull requests:**




## [2.3.4](https://github.com/networknt/light-lambda-native/tree/2.3.4) (2026-05-05)


**Merged pull requests:**




## [2.3.3](https://github.com/networknt/light-lambda-native/tree/2.3.3) (2026-02-19)


**Merged pull requests:**




## [2.3.2](https://github.com/networknt/light-lambda-native/tree/2.3.2) (2026-02-02)


**Merged pull requests:**




## [2.3.1](https://github.com/networknt/light-lambda-native/tree/2.3.1) (2025-09-19)


**Merged pull requests:**




## [2.3.0](https://github.com/networknt/light-lambda-native/tree/2.3.0) (2025-06-25)


**Merged pull requests:**




## [2.2.2](https://github.com/networknt/light-lambda-native/tree/2.2.2) (2025-06-05)


**Merged pull requests:**




## [2.2.1](https://github.com/networknt/light-lambda-native/tree/2.2.1) (2025-03-22)


**Merged pull requests:**




## [2.2.0](https://github.com/networknt/light-lambda-native/tree/2.2.0) (2025-02-12)


**Merged pull requests:**




## [2.1.37](https://github.com/networknt/light-lambda-native/tree/2.1.37) (2024-09-20)


**Merged pull requests:**


## [2.1.36](https://github.com/networknt/light-lambda-native/tree/2.1.36) (2024-08-27)


**Merged pull requests:**


## [2.1.35](https://github.com/networknt/light-lambda-native/tree/2.1.35) (2024-08-17)


**Merged pull requests:**


## [2.1.34](https://github.com/networknt/light-lambda-native/tree/2.1.34) (2024-06-22)


**Merged pull requests:**




## [2.1.33](https://github.com/networknt/light-lambda-native/tree/2.1.33) (2024-06-22)

**Merged pull requests:**
