package org.mockserver.oidc;

import org.mockserver.codec.UrlEncodedFormBody;
import org.mockserver.mock.action.ExpectationResponseCallback;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;

import java.util.Map;

import static org.mockserver.model.HttpResponse.response;

/**
 * Mock OAuth2 token revocation endpoint (RFC 7009).
 *
 * <p>Records the presented {@code token} as revoked so {@link OidcIntrospectionCallback} subsequently
 * reports it inactive. Previously this endpoint returned a static 200 and did nothing, so a token
 * introspected as {@code active:true} immediately after being revoked — which made
 * "my application rejects a revoked token" a test that passes while proving nothing.
 *
 * <p>Per RFC 7009 §2.2 the endpoint returns 200 regardless of whether the token was recognised
 * (an unknown token is already "not active", which is the requested outcome), so a client cannot use
 * the revocation endpoint as a token oracle.
 */
public class OidcRevocationCallback implements ExpectationResponseCallback {

    @Override
    public HttpResponse handle(HttpRequest request) {
        Map<String, String> form = UrlEncodedFormBody.decode(request.getBodyAsText());
        if (form == null) {
            return UrlEncodedFormBody.tooManyParametersJsonResponse();
        }
        String token = form.get("token");
        if (token != null && !token.isEmpty()) {
            OidcAuthorizationStore.getInstance().revokeToken(token);
        }
        // RFC 7009 §2.2: 200 with an empty body, whether or not the token was recognised.
        return response()
            .withStatusCode(200)
            .withHeader("cache-control", "no-store")
            .withHeader("pragma", "no-cache")
            .withBody("");
    }

}
