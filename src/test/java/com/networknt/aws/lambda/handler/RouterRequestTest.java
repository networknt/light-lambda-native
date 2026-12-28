package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RouterRequestTest {
    @ParameterizedTest
    @ValueSource(strings = {"GET", "DELETE", "POST", "PUT", "PATCH"})
    void forwardsOrdinaryHeadersAndAllowsAbsentBody(String method) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var received = new AtomicReference<String>();
        server.createContext("/", http -> {
            try (http) {
                var headers = http.getRequestHeaders();
                for (String name : new String[]{"Keep-Alive", "Proxy-Connection", "TE", "Trailer", "X-Hop", "X-Other"}) {
                    if (headers.containsKey(name)) {
                        received.set("forwarded " + name);
                        http.sendResponseHeaders(400, -1);
                        return;
                    }
                }
                received.set(http.getRequestMethod() + ":" + headers.getFirst("X-Test") + ":"
                        + headers.getFirst("Host") + ":" + http.getRequestBody().readAllBytes().length);
                http.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try {
            var router = new LambdaRouterMiddleware() {
                @Override
                protected String resolveHost(String id) {
                    return "http://127.0.0.1:" + server.getAddress().getPort();
                }
            };
            for (boolean restricted : new boolean[]{false, true}) {
                var headers = new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "fixture", "X-Test", "keep"));
                if (restricted) headers.putAll(Map.of("hOsT", "original.invalid", "Connection", "close, X-Hop",
                        "CONTENT-length", "321", "Expect", "100-continue", "Upgrade", "custom"));
                if (restricted) headers.putAll(Map.of("Keep-Alive", "timeout=5", "Proxy-Connection", "close",
                        "TE", "trailers", "Trailer", "Digest", "x-hop", "drop", "X-Other", "drop"));
                var exchange = new LightLambdaExchange(new LambdaContext("empty"), null);
                exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withHttpMethod(method)
                        .withPath("/v1/pets").withHeaders(headers).withIsBase64Encoded(restricted)
                        .withMultiValueHeaders(Map.of("connection", java.util.List.of("X-Other"))));
                received.set(null);
                assertEquals(200, router.execute(exchange).getStatusCode());
                assertEquals(method + ":keep:127.0.0.1:" + server.getAddress().getPort() + ":0", received.get());
            }
        } finally {
            server.stop(0);
        }
    }
}
