package org.mockserver.netty.integration.mock;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.client.MockServerClient;
import org.mockserver.codec.ExpandedParameterDecoder;
import org.mockserver.netty.MockServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.Parameter.param;
import static org.mockserver.model.ParameterBody.params;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * A url-encoded form body is decoded into at most {@link ExpandedParameterDecoder#MAX_FORM_PARAMETERS} parameters:
 * a body with more does not match a form parameter body matcher, and a warning is logged.
 */
public class FormParameterLimitIntegrationTest {

    private static MockServer mockServer;
    private static MockServerClient mockServerClient;

    @BeforeClass
    public static void startServer() {
        mockServer = new MockServer(configuration().logLevel("WARN").startupWarmup(false), 0);
        mockServerClient = new MockServerClient("127.0.0.1", mockServer.getLocalPort());
        mockServerClient
            .when(request().withMethod("POST").withPath("/form-limit").withBody(params(param("wanted", "yes"))))
            .respond(response().withStatusCode(200).withBody("matched"));
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServerClient);
        stopQuietly(mockServer);
    }

    private static String formBody(int parameterCount) {
        StringBuilder body = new StringBuilder("wanted=yes");
        for (int i = 1; i < parameterCount; i++) {
            body.append("&p").append(i).append("=").append(i);
        }
        return body.toString();
    }

    @Test
    public void shouldMatchAFormBodyWithAsManyParametersAsTheLimit() throws IOException {
        assertThat(post(formBody(ExpandedParameterDecoder.MAX_FORM_PARAMETERS)), is(200));
    }

    @Test
    public void shouldNotMatchAFormBodyWithMoreParametersThanTheLimit() throws IOException {
        assertThat(post(formBody(ExpandedParameterDecoder.MAX_FORM_PARAMETERS + 1)), is(404));
        assertThat(mockServerClient.retrieveLogMessages(null), containsString("form body has more than 1000 parameter values, so it is treated as not matching form parameter and JSON Schema body matchers"));
    }

    private static int post(String body) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + mockServer.getLocalPort() + "/form-limit").openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        try (OutputStream out = connection.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int status = connection.getResponseCode();
        connection.disconnect();
        return status;
    }
}
