package com.networknt.aws.lambda.handler;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.aws.lambda.handler.middleware.router.LambdaRouterMiddleware;
import com.networknt.aws.lambda.handler.middleware.transformer.ResponseTransformerMiddleware;
import com.networknt.aws.lambda.utility.HeaderKey;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class RouterResponseTest {
    private LightLambdaExchange route(String method, int status, String type, String encoding, byte[] bytes) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", http -> {
            try (http) {
                http.getRequestBody().readAllBytes();
                var headers = http.getResponseHeaders();
                if (type != null) headers.set("content-type", type);
                if (encoding != null) headers.set("Content-Encoding", encoding);
                headers.set("Connection", "X-Hop");
                headers.set("X-Hop", "remove");
                http.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
                if (bytes.length > 0) http.getResponseBody().write(bytes);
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
            var exchange = new LightLambdaExchange(new LambdaContext("response"), null);
            exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withHttpMethod(method)
                    .withPath("/v1/pets/sequence").withBody("{}")
                    .withHeaders(new HashMap<>(Map.of(HeaderKey.SERVICE_ID, "fixture", "Accept-Encoding", "gzip"))));
            assertEquals(200, router.execute(exchange).getStatusCode());
            assertEquals(status, exchange.getResponse().getStatusCode());
            return exchange;
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "DELETE", "POST", "PUT", "PATCH"})
    void preservesCompressedJson(String method) throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(buffer)) {
            gzip.write("{\"name\":\"café\"}".getBytes(StandardCharsets.UTF_8));
        }
        var response = route(method, 200, "application/json", "gzip", buffer.toByteArray()).getResponse();
        assertTrue(response.getIsBase64Encoded());
        assertArrayEquals(buffer.toByteArray(), Base64.getDecoder().decode(response.getBody()));
        assertEquals("gzip", response.getHeaders().get("content-encoding"));
        assertEquals("application/json", response.getHeaders().get("content-type"));
        for (String name : new String[]{"content-length", "transfer-encoding", "connection", "x-hop"}) {
            assertFalse(response.getHeaders().containsKey(name), name);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/pdf", "image/png", "application/octet-stream", "unknown/type", "", "text/plain"})
    void preservesOpaqueOrInvalidTextOnBackendErrors(String type) throws Exception {
        byte[] data = {0, -1, 42, -128};
        var response = route("POST", 502, type.isEmpty() ? null : type, null, data).getResponse();
        assertTrue(response.getIsBase64Encoded());
        assertArrayEquals(data, Base64.getDecoder().decode(response.getBody()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "application/yaml", "application/x-ndjson"})
    void preservesUncodedUtf8RegardlessOfMediaType(String type) throws Exception {
        var text = "café 東京";
        var response = route("GET", 200, type.isEmpty() ? null : type, null,
                text.getBytes(StandardCharsets.UTF_8)).getResponse();
        assertFalse(response.getIsBase64Encoded());
        assertEquals(text, response.getBody());
    }

    @Test
    void noOpRuleCannotPassAnOpaqueResponse() throws Exception {
        var exchange = route("POST", 200, "text/plain", "gzip", new byte[]{1, 2, 3});
        var status = new ResponseTransformerMiddleware("reqtrans_test").execute(exchange);
        assertTrue(exchange.isChainStopped());
        assertEquals("ERR14004", status.getCode());
        assertFalse(exchange.getResponse().getBody().contains("AQID"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ", identity, ,", "identity,,identity"})
    void ignoresEmptyContentCodings(String coding) throws Exception {
        byte[] bytes = "café".getBytes(StandardCharsets.UTF_8);
        var response = route("GET", 200, "text/plain", coding, bytes).getResponse();
        assertFalse(response.getIsBase64Encoded());
        assertEquals("café", response.getBody());
        assertTrue(route("GET", 200, "text/plain", coding + ",gzip", bytes).getResponse().getIsBase64Encoded());
    }

    @Test
    void preservesTextAndEmptyResponses() throws Exception {
        var text = route("GET", 200, "application/problem+json", null, "東京".getBytes(StandardCharsets.UTF_8)).getResponse();
        assertFalse(text.getIsBase64Encoded());
        assertEquals("東京", text.getBody());
        var empty = route("DELETE", 204, null, null, new byte[0]).getResponse();
        assertFalse(empty.getIsBase64Encoded());
        assertEquals("", empty.getBody());
    }

    @Test
    void headerRulesCanRunWithoutChangingOpaqueBytes() throws Exception {
        byte[] bytes = {-1, 0};
        var exchange = route("POST", 200, "image/png", null, bytes);
        assertEquals(200, new ResponseTransformerMiddleware("reqtrans_test").execute(exchange).getStatusCode());
        var response = exchange.getResponse();
        assertEquals("yes", response.getHeaders().get("X-Checked"));
        assertTrue(response.getIsBase64Encoded());
        assertArrayEquals(bytes, Base64.getDecoder().decode(response.getBody()));
    }

    @Test
    void validationRulesCanStillRejectOpaqueResponses() throws Exception {
        var exchange = route("POST", 200, "application/json", "br", new byte[]{-1, 0});
        new ResponseTransformerMiddleware("reqtrans_test").execute(exchange);
        assertTrue(exchange.isChainStopped());
        assertEquals(403, exchange.getResponse().getStatusCode());
    }

    @Test
    void doesNotReplaceOpaqueContentWithTextFromARule() throws Exception {
        var exchange = route("POST", 200, "application/pdf", null, new byte[]{-1, 0});
        var status = new ResponseTransformerMiddleware("reqtrans_test").execute(exchange);
        assertEquals("ERR14004", status.getCode());
        assertTrue(exchange.isChainStopped());
    }
}
