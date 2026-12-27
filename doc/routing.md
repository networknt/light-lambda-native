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
