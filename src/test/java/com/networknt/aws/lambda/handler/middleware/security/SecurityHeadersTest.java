package com.networknt.aws.lambda.handler.middleware.security;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.networknt.security.SecurityConfig;
import com.networknt.utility.Constants;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SecurityHeadersTest {
    @ParameterizedTest
    @ValueSource(strings = {HeaderKey.AUTHORIZATION, HeaderKey.SCOPE_TOKEN, Constants.CALLER_ID_STRING})
    void rejectsAmbiguityBeforeTokenVerification(String name) {
        var config = SecurityConfig.load();
        var exchange = new LightLambdaExchange(new LambdaContext("headers"), null);
        exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath("/v1/pets")
                .withHeaders(Map.of(name, "last"))
                .withMultiValueHeaders(Map.of(name.toUpperCase(Locale.ROOT), List.of("first", "last"))));
        assertEquals(400, new JwtVerifyMiddleware(config, null).handleJwt(exchange, null, "/v1/pets", null).getStatusCode());
        assertEquals(400, new SwtVerifyMiddleware(config, null).handleSwt(exchange, "/v1/pets", null).getStatusCode());
    }
}
