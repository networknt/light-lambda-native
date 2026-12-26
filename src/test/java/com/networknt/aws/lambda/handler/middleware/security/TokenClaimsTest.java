package com.networknt.aws.lambda.handler.middleware.security;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.LambdaContext;
import com.networknt.aws.lambda.LightLambdaExchange;
import com.networknt.client.oauth.TokenInfo;
import com.networknt.monad.Failure;
import com.networknt.monad.Result;
import com.networknt.monad.Success;
import com.networknt.security.JwtVerifier;
import com.networknt.security.SecurityConfig;
import com.networknt.security.SwtVerifier;
import com.networknt.status.Status;
import org.jose4j.jwt.JwtClaims;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TokenClaimsTest {
    private final SecurityConfig config = SecurityConfig.load("security-claims");

    private LightLambdaExchange request(String token) {
        var exchange = new LightLambdaExchange(new LambdaContext("claims"), null);
        exchange.setInitialRequest(new APIGatewayProxyRequestEvent().withPath("/pets"));
        exchange.getRequest().setHeaders(Map.of("Authorization", "Bearer " + token,
                "X-Subject", "untrusted", "x-subject", "untrusted",
                "X-ISSUER", "untrusted", "x-issuer", "untrusted"));
        exchange.getRequest().setMultiValueHeaders(Map.of(
                "X-Subject", List.of("untrusted"), "X-SUBJECT", List.of("untrusted"),
                "X-Issuer", List.of("untrusted"), "x-issuer", List.of("untrusted"),
                "Other", List.of("a", "b")));
        return exchange;
    }

    @Test
    void shortInvalidJwtReturnsUnauthorized() {
        var handler = new JwtVerifyMiddleware(config, new JwtVerifier(config));
        assertEquals(401, handler.execute(request("bad")).getStatusCode());
    }

    @Test
    void jwtSkipsMissingClaimAndForwardsLaterClaim() {
        var handler = new JwtVerifyMiddleware(config, new JwtVerifier(config) {
            @Override
            public JwtClaims verifyJwt(String jwt, boolean ignoreExpiry, boolean isToken, String prefix,
                                       String path, List<String> services) {
                var claims = new JwtClaims();
                claims.setIssuer("issuer");
                return claims;
            }
        });
        var exchange = request("fixture-token");
        assertEquals(200, handler.execute(exchange).getStatusCode());
        assertEquals(Map.of("Authorization", "Bearer fixture-token", "X-Issuer", "issuer"),
                exchange.getRequest().getHeaders());
        assertEquals(Map.of("Other", List.of("a", "b")), exchange.getRequest().getMultiValueHeaders());
    }

    @Test
    void swtReturnsVerifierStatusAndSkipsAbsentClaims() {
        var handler = new SwtVerifyMiddleware(config, new SwtVerifier(config) {
            @Override
            public Result<TokenInfo> verifySwt(String token, String path, List<String> services,
                                                String clientId, String clientSecret) {
                if ("bad".equals(token)) return Failure.of(new Status("ERR10000"));
                var info = new TokenInfo();
                info.setIss("issuer");
                return Success.of(info);
            }
        });
        assertEquals(401, handler.execute(request("bad")).getStatusCode());
        var exchange = request("fixture-token");
        assertEquals(200, handler.execute(exchange).getStatusCode());
        assertEquals(Map.of("Authorization", "Bearer fixture-token", "X-Issuer", "issuer"),
                exchange.getRequest().getHeaders());
        assertEquals(Map.of("Other", List.of("a", "b")), exchange.getRequest().getMultiValueHeaders());
    }
}
