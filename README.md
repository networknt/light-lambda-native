## Build and package

Use Maven with JDK 25 (the Java version declared in `pom.xml`):

```sh
mvn clean verify
```

The executable shaded JAR is `target/lambda-native-<version>.jar`, with the
version taken from `pom.xml`. Customers can use this JAR with a compatible
GraalVM Native Image installation to build their own native binary.

To build the Linux native binary and AWS Lambda custom-runtime ZIP, install
Docker and `zip`, then run:

```sh
bash native-image-linux.sh
```

The script runs `mvn clean install`, reads the JAR name and Java version from
Maven, and uses `ghcr.io/graalvm/native-image-community:<maven.compiler.target>`.
Set `GRAALVM_IMAGE` to select a pinned image compatible with that Java version.
Docker builds for its host architecture; use a host matching your Lambda
architecture and verify the resulting binary against your chosen Lambda runtime.
The ZIP is `lambda-native-custom-runtime.zip` and contains executable
`lambda-native` and `bootstrap` files. HTTP and HTTPS protocols are enabled.
Build or packaging failures stop the script with a nonzero exit status.

Use a matching `com.networknt:schema-validator` build containing the repeated
parameter checks from [light-aws-lambda#218](https://github.com/networknt/light-aws-lambda/issues/218).
The native middleware passes both event maps to `RequestValidator.validateRequest`
once. It checks each repeated scalar and validates arrays as collections.
Older snapshots can compile while skipping checks. Run `mvn clean verify` with
the resolved validator before packaging.

Before release, follow the [deployed API Gateway verification procedure](doc/gateway-verification.md)
for both native release candidates.

Run the native-build script regression tests separately with Python 3 and `zip`:

```sh
python3 tests/test_native_image_script.py
```

These tests stub Maven and Docker to check packaging and failure handling.
They are not run by Maven or the current CI workflow.

After building the native executable, run the packaged handler check with Python 3.

```sh
python3 tests/native_packaged_handlers_smoke.py
```

This uses a loopback Lambda Runtime API and loads the shaded JAR's configuration
files from a temporary directory. It checks handler startup, a successful health
request and rejection of an unlisted origin. For browser clients, set
`cors.allowedOrigins` in `values.yml` before upgrading. CORS defaults to enabled
with no allowed origins, so requests with an `Origin` header on the default chain
receive HTTP 403 (`ERR10092`) until that origin is allowed.

### Test with Main

We have provided a Main class in the src folder for testing all the middleware handlers with a sample request. You can run the Main class within your IDE with debug mode to see how each middleware handler works.

Before running the Main class, you need to disable the DynamoDbCacheManager as it depends on the AWS environment. To do that you need to common out the service.yml section in the values.yml

```
# ------------< Service Config >-------------
service.singletons:
#  - com.networknt.cache.CacheManager:
#      - com.networknt.aws.lambda.cache.DynamoDbCacheManager
# -------------------------------------------
```

If you want to enable the JWT verification, you need to make sure the token use in the Main class is matching the jwk configuration in the values.yml

```
# client.yml
client.tokenKeyServerUrl: https://networknt.oktapreview.com
client.tokenKeyUri: /oauth2/aus66u5cybTrCsbZs1d6/v1/keys
```

If everything works fine, you should see the following error that indicate all middleware handlers are passed and the AWS Lambda invocation is failed. This is because we are testing without AWS environment.

```
software.amazon.awssdk.services.lambda.model.ResourceNotFoundException: Function not found: arn:aws:lambda:ca-central-1:964637446810:function:PetstoreNativeLambdaProxyFunction (Service: Lambda, Status Code: 404, Request ID: daefb25c-6d31-4efa-b662-69bc2f0fc87d)
	at software.amazon.awssdk.core.internal.http.CombinedResponseHandler.handleErrorResponse(CombinedResponseHandler.java:125)
	at software.amazon.awssdk.core.internal.http.CombinedResponseHandler.handleResponse(CombinedResponseHandler.java:82)
	at software.amazon.awssdk.core.internal.http.CombinedResponseHandler.handle(CombinedResponseHandler.java:60)
	at software.amazon.awssdk.core.internal.http.CombinedResponseHandler.handle(CombinedResponseHandler.java:41)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.HandleResponseStage.execute(HandleResponseStage.java:50)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.HandleResponseStage.execute(HandleResponseStage.java:38)
	at software.amazon.awssdk.core.internal.http.pipeline.RequestPipelineBuilder$ComposingRequestPipelineStage.execute(RequestPipelineBuilder.java:206)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.ApiCallAttemptTimeoutTrackingStage.execute(ApiCallAttemptTimeoutTrackingStage.java:72)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.ApiCallAttemptTimeoutTrackingStage.execute(ApiCallAttemptTimeoutTrackingStage.java:42)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.TimeoutExceptionHandlingStage.execute(TimeoutExceptionHandlingStage.java:78)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.TimeoutExceptionHandlingStage.execute(TimeoutExceptionHandlingStage.java:40)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.ApiCallAttemptMetricCollectionStage.execute(ApiCallAttemptMetricCollectionStage.java:55)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.ApiCallAttemptMetricCollectionStage.execute(ApiCallAttemptMetricCollectionStage.java:39)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.RetryableStage.execute(RetryableStage.java:81)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.RetryableStage.execute(RetryableStage.java:36)
	at software.amazon.awssdk.core.internal.http.pipeline.RequestPipelineBuilder$ComposingRequestPipelineStage.execute(RequestPipelineBuilder.java:206)
	at software.amazon.awssdk.core.internal.http.StreamManagingStage.execute(StreamManagingStage.java:56)
	at software.amazon.awssdk.core.internal.http.StreamManagingStage.execute(StreamManagingStage.java:36)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.ApiCallTimeoutTrackingStage.executeWithTimer(ApiCallTimeoutTrackingStage.java:80)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.ApiCallTimeoutTrackingStage.execute(ApiCallTimeoutTrackingStage.java:60)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.ApiCallTimeoutTrackingStage.execute(ApiCallTimeoutTrackingStage.java:42)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.ApiCallMetricCollectionStage.execute(ApiCallMetricCollectionStage.java:50)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.ApiCallMetricCollectionStage.execute(ApiCallMetricCollectionStage.java:32)
	at software.amazon.awssdk.core.internal.http.pipeline.RequestPipelineBuilder$ComposingRequestPipelineStage.execute(RequestPipelineBuilder.java:206)
	at software.amazon.awssdk.core.internal.http.pipeline.RequestPipelineBuilder$ComposingRequestPipelineStage.execute(RequestPipelineBuilder.java:206)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.ExecutionFailureExceptionReportingStage.execute(ExecutionFailureExceptionReportingStage.java:37)
	at software.amazon.awssdk.core.internal.http.pipeline.stages.ExecutionFailureExceptionReportingStage.execute(ExecutionFailureExceptionReportingStage.java:26)
	at software.amazon.awssdk.core.internal.http.AmazonSyncHttpClient$RequestExecutionBuilderImpl.execute(AmazonSyncHttpClient.java:224)
	at software.amazon.awssdk.core.internal.handler.BaseSyncClientHandler.invoke(BaseSyncClientHandler.java:103)
	at software.amazon.awssdk.core.internal.handler.BaseSyncClientHandler.doExecute(BaseSyncClientHandler.java:173)
	at software.amazon.awssdk.core.internal.handler.BaseSyncClientHandler.lambda$execute$1(BaseSyncClientHandler.java:80)
	at software.amazon.awssdk.core.internal.handler.BaseSyncClientHandler.measureApiCallSuccess(BaseSyncClientHandler.java:182)
	at software.amazon.awssdk.core.internal.handler.BaseSyncClientHandler.execute(BaseSyncClientHandler.java:74)
	at software.amazon.awssdk.core.client.handler.SdkSyncClientHandler.execute(SdkSyncClientHandler.java:45)
	at software.amazon.awssdk.awscore.client.handler.AwsSyncClientHandler.execute(AwsSyncClientHandler.java:53)
	at software.amazon.awssdk.services.lambda.DefaultLambdaClient.invoke(DefaultLambdaClient.java:2792)
	at com.networknt.aws.lambda.handler.middleware.proxy.LambdaProxyMiddleware.invokeFunction(LambdaProxyMiddleware.java:104)
	at com.networknt.aws.lambda.handler.middleware.proxy.LambdaProxyMiddleware.execute(LambdaProxyMiddleware.java:66)
	at com.networknt.aws.lambda.handler.middleware.MiddlewareRunnable.run(MiddlewareRunnable.java:23)
	at java.base/java.lang.Thread.run(Thread.java:829)
	at com.networknt.aws.lambda.handler.chain.ChainLinkWorker.run(ChainLinkWorker.java:21)
	at java.base/java.util.concurrent.Executors$RunnableAdapter.call(Executors.java:515)
	at java.base/java.util.concurrent.FutureTask.run$$$capture(FutureTask.java:264)
	at java.base/java.util.concurrent.FutureTask.run(FutureTask.java)
	at java.base/java.util.concurrent.ThreadPoolExecutor.runWorker(ThreadPoolExecutor.java:1128)
	at java.base/java.util.concurrent.ThreadPoolExecutor$Worker.run(ThreadPoolExecutor.java:628)
	at java.base/java.lang.Thread.run(Thread.java:829)
```

## Lambda Native Proxy

### [About](doc/about.md)
### [Benefit](doc/benefit.md)
### [Limitation](doc/limitation.md)
### [Architecture](doc/architecture.md)
### [Design](doc/design.md)

## Middleware Handlers

### [AuditMiddleware](doc/audit.md)
### [LambdaProxyMiddleware](doc/proxy.md)
### [LambdaRouterMiddleware and routed request checks](doc/routing.md)

## Unified security and API keys

On a matching `pathPrefixAuths` rule, enabling `basic`, `jwt` or `swt` requires an `Authorization` header. The middleware ignores `apikey: true` on that rule. A valid API key alone still returns `ERR10002`. To authenticate with an API key, set `apikey: true` on a prefix with all three Authorization methods disabled.

## Basic Auth credential hardening

See [A20/A25 assessment and credential ownership](doc/security/basic-auth-credentials.md) for the scoped Basic Auth hardening and remaining memory/logging limits.

### Routed query parameters

For a name in the API Gateway multi-value query map, the HTTP router forwards the values in order. With request validation enabled, each value must pass the operation's query schema. For single-value events, the handler also stores path variables in the query map. A query parameter identical in name and value to a path variable is omitted unless the multi-value map includes it.

### Routed HTTP response bodies

The router returns uncompressed, valid UTF-8 as text even if Content-Type is missing or unfamiliar. Compressed bytes and invalid UTF-8 use Base64 with `isBase64Encoded: true`. Empty responses remain empty. The router drops transport headers including Content-Length. When body auditing is enabled, nonempty Base64 request and response bodies appear as `[base64 body omitted]`. Empty or missing bodies have no audit field.

For REST API Lambda proxy integrations, [configure binary media types in API Gateway](https://docs.aws.amazon.com/apigateway/latest/developerguide/lambda-proxy-binary-media.html). Include compressed responses even when the underlying type is JSON. Check the first media type in the client's Accept header. Test browsers and review payload limits because Base64 increases the size of the Lambda response.

Response transformation rules still run. For opaque HTTP responses they receive `responseBodyBase64` instead of `responseBody`. Each matching rule must either reject the response or explicitly return `acceptOpaqueResponse: true` after applying its policy. Header-only rules can opt in. A missing opt-in or a text replacement fails with `ERR14004`. A single-action rule whose conditions evaluate to false runs no action, so it cannot opt in and the response fails. If the policy permits opaque content in that case, add a second action for the false branch that explicitly accepts it. Otherwise configure the upstream service to return uncompressed UTF-8 on that route. See [#265](https://github.com/networknt/light-lambda-native/issues/265).

### Repeated HTTP headers

The HTTP router forwards each value in `multiValueHeaders` in order. Names are case-insensitive and the single-value map supplies missing names. The router excludes transport headers and `service_id`. Header sanitization covers both maps and OpenAPI validation checks repeated values before dispatch.

Send each credential header only once. The security handlers reject repeated headers, case variants and disagreements between the single and multi-value maps with HTTP 400. This includes configured API key and SWT client headers. A single identical value in each map is accepted.

Routed responses include the first value in `headers` and all values in `multiValueHeaders`, including separate `Set-Cookie` fields. Use the multi-value map when reading repeated headers.
