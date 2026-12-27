package com.networknt.aws.lambda.middleware.header;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyResponseEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.header.RequestHeaderMiddleware;
import com.networknt.aws.lambda.handler.middleware.header.ResponseHeaderMiddleware;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MultiValueHeaderTest {
    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true"})
    void requestAppliesGlobalAndPathRules(boolean single, boolean multi) {
        var exchange = exchange();
        var request = exchange.getRequest();
        request.setHeaders(single ? new HashMap<>(Map.of("HEADER1", "old", "Key1", "old", "HEADERA", "old")) : null);
        request.setMultiValueHeaders(multi ? Map.of("Header1", List.of("a", "b"), "KEY1", List.of("a", "b"),
                "headerB", List.of("old"), "KEYA", List.of("old"), "Other", List.of("x", "y")) : null);

        new RequestHeaderMiddleware("header_test").execute(exchange);

        verify(request.getHeaders(), request.getMultiValueHeaders(), single, multi,
                Map.of("key1", "value1", "key2", "value2", "keya", "valueA", "keyb", "valueB"), "Other");
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true"})
    void responseAppliesGlobalAndPathRules(boolean single, boolean multi) {
        var exchange = exchange();
        exchange.getFinalizedRequest(false);
        var response = new APIGatewayProxyResponseEvent().withStatusCode(200);
        response.setHeaders(single ? new HashMap<>(Map.of("HEADER3", "old", "KEY3", "old", "headerC", "old")) : null);
        response.setMultiValueHeaders(multi ? Map.of("Header3", List.of("a", "b"), "Key3", List.of("a", "b"),
                "HEADERD", List.of("old"), "keyc", List.of("old"), "Set-Cookie", List.of("x", "y")) : null);
        exchange.setInitialResponse(response);

        new ResponseHeaderMiddleware("header_test").execute(exchange);

        verify(response.getHeaders(), response.getMultiValueHeaders(), single, multi,
                Map.of("key3", "value3", "key4", "value4", "keyc", "valueC", "keyd", "valueD"), "Set-Cookie");
    }

    private LightLambdaExchange exchange() {
        var exchange = new LightLambdaExchange(new LambdaContext("headers"), null);
        exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath("/v1/pets/42"));
        return exchange;
    }

    private void verify(Map<String, String> headers, Map<String, List<String>> repeated,
                        boolean single, boolean multi, Map<String, String> expected, String untouched) {
        if (single) {
            assertEquals(expected.size(), headers.size());
            headers.forEach((key, value) -> assertEquals(expected.get(key.toLowerCase(java.util.Locale.ROOT)), value));
        } else {
            assertNull(headers);
        }
        if (multi) {
            assertEquals(List.of("x", "y"), repeated.get(untouched));
            assertEquals(expected.size() + 1, repeated.size());
            expected.forEach((name, value) -> assertTrue(repeated.entrySet().stream()
                    .anyMatch(e -> name.equalsIgnoreCase(e.getKey()) && List.of(value).equals(e.getValue())), name));
        } else {
            assertNull(repeated);
        }
    }
}
