package org.mockserver.codec;

import org.mockserver.model.HttpResponse;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.mockserver.model.HttpResponse.response;

/**
 * Reads the url-encoded form bodies sent to MockServer's built-in OIDC and SAML endpoints, which are limited to
 * {@link ExpandedParameterDecoder#MAX_FORM_PARAMETERS} parameters, as form bodies are for matching.
 */
public final class UrlEncodedFormBody {

    public static final int MAX_PARAMETERS = ExpandedParameterDecoder.MAX_FORM_PARAMETERS;
    private static final String TOO_MANY_PARAMETERS = "the request body has more than " + MAX_PARAMETERS + " parameters";

    private UrlEncodedFormBody() {
    }

    /**
     * @return the body's non-empty {@code name=value} pairs, in order and not decoded, or {@code null} when it has
     * more than {@link #MAX_PARAMETERS}
     */
    public static List<String> pairs(String body) {
        List<String> pairs = new ArrayList<>();
        if (body == null || body.isEmpty()) {
            return pairs;
        }
        int start = 0;
        while (start < body.length()) {
            int end = body.indexOf('&', start);
            if (end < 0) {
                end = body.length();
            }
            if (end > start) {
                if (pairs.size() == MAX_PARAMETERS) {
                    return null;
                }
                pairs.add(body.substring(start, end));
            }
            start = end + 1;
        }
        return pairs;
    }

    /**
     * @return the body's parameters, decoded as UTF-8, a later value of a name replacing an earlier one and a name
     * without {@code =} having the value "", or {@code null} when the body has more than {@link #MAX_PARAMETERS}
     */
    public static Map<String, String> decode(String body) {
        List<String> pairs = pairs(body);
        if (pairs == null) {
            return null;
        }
        Map<String, String> form = new HashMap<>();
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                form.put(urlDecode(pair), "");
            } else {
                form.put(urlDecode(pair.substring(0, eq)), urlDecode(pair.substring(eq + 1)));
            }
        }
        return form;
    }

    public static String urlDecode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    /**
     * A 400 {@code invalid_request} (RFC 6749 section 5.2) for a body over the limit.
     */
    public static HttpResponse tooManyParametersJsonResponse() {
        return response()
            .withStatusCode(400)
            .withHeader("content-type", "application/json; charset=utf-8")
            .withHeader("cache-control", "no-store")
            .withHeader("pragma", "no-cache")
            .withBody("{\"error\":\"invalid_request\",\"error_description\":\"" + TOO_MANY_PARAMETERS + "\"}");
    }

    /**
     * A plain-text 400 for a body over the limit.
     */
    public static HttpResponse tooManyParametersTextResponse() {
        return response()
            .withStatusCode(400)
            .withHeader("content-type", "text/plain; charset=utf-8")
            .withBody(TOO_MANY_PARAMETERS);
    }
}
