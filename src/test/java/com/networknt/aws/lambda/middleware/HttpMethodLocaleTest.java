package com.networknt.aws.lambda.middleware;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.TestUtils;
import com.networknt.aws.lambda.handler.middleware.specification.OpenApiMiddleware;
import com.networknt.aws.lambda.handler.middleware.transformer.RequestTransformerMiddleware;
import com.networknt.aws.lambda.handler.middleware.transformer.ResponseTransformerMiddleware;
import com.networknt.openapi.OpenApiHelper;
import com.networknt.utility.Constants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.api.util.DefaultLocale;

import java.util.Map;

import static com.networknt.aws.lambda.handler.middleware.audit.AuditMiddleware.AUDIT_ATTACHMENT_KEY;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
@DefaultLocale("tr-TR")
class HttpMethodLocaleTest {
    private LightLambdaExchange options(String path) {
        var request = TestUtils.createTestRequestEvent();
        request.setPath(path);
        request.setHttpMethod("OPTIONS");
        var exchange = new LightLambdaExchange(new LambdaContext("options"), null);
        exchange.setInitialRequest(request);
        return exchange;
    }

    @Test
    void findsOpenApiOperationAndAuditEndpoint() throws Exception {
        var previous = OpenApiMiddleware.helper;
        try {
            var middleware = new OpenApiMiddleware();
            OpenApiMiddleware.helper = new OpenApiHelper("""
                    {"openapi":"3.0.0","info":{"title":"Test","version":"1"},
                     "paths":{"/pets":{"options":{"responses":{"204":{"description":"OK"}}}}}}
                    """);
            var exchange = options("/pets");
            middleware.execute(exchange);
            var audit = (Map<?, ?>) exchange.getAttachment(AUDIT_ATTACHMENT_KEY);
            assertNotNull(audit);
            assertEquals("/pets@options", audit.get(Constants.ENDPOINT_STRING));
            assertNotNull(audit.get(Constants.OPENAPI_OPERATION_STRING));
        } finally {
            OpenApiMiddleware.helper = previous;
        }
    }

    @Test
    void findsRequestValidationRule() {
        var exchange = options("/v2/pets");
        new RequestTransformerMiddleware("reqtrans_test").execute(exchange);
        assertEquals(401, exchange.getResponse().getStatusCode());
    }

    @Test
    void findsResponseTransformationRule() {
        var exchange = options("/v1/pets");
        exchange.setInitialResponse(new APIGatewayProxyResponseEvent().withStatusCode(200).withBody("{}"));
        new ResponseTransformerMiddleware().execute(exchange);
        assertEquals("{\"newField\":\"newValue\"}", exchange.getResponse().getBody());
    }
}
