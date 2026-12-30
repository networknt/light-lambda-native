The AuditMiddleware implements the same cross-cutting concern like the light-4j [AuditHandler](https://doc.networknt.com/concern/audit/) to capture the important information about the application for business partners. It shares the same [audit.yml](https://github.com/networknt/light-4j/blob/master/audit-config/src/main/resources/config/audit.yml) config file.

For each request that is proxied by the lambda-native to the downstream Lambda function, we will create an audit log in the cloud watch. In order to help users to inject the audit log into different subsystems for further processing, we have added "LambdaNativeAuditLog" as the prefix for the log entry. Here is an example.

```
2024-06-10T16:17:44.195-04:00	LambdaNativeAuditLog {"timestamp":1718050663634,"X-Correlation-Id":"3YpCUDlMTFiQ9hJfCWfnYw","serviceId":"com.networknt.market-1.0.1","statusCode":200,"responseTime":561}
```

When body auditing and masking are both enabled, a single unsupported JSON match causes the entire request or response body to be recorded as `[body omitted]`. This applies even if another field was masked successfully. The audit middleware accepts strings, 32-bit integers, nulls and flat arrays of these values. A matched object, boolean, decimal or larger integer triggers omission, including inside a matched array.

When a rule matches an entire array containing `null`, older versions of the light-4j `mask` jar cause the middleware to record `[body omitted]`. With the fix for [#286](https://github.com/networknt/light-lambda-native/issues/286), masking preserves the `null` elements and masks the other supported values.

Unmatched fields keep their original values, so configure rules for every sensitive field. If masking leaves the whole body unchanged, the middleware omits it.

For more information on how to config the AuditMiddleware, please refer to [AuditHandler](https://doc.networknt.com/concern/audit/)
