package org.mockserver.mockservlet;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.socket.PortFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * The data-plane error kinds a WAR serves, written by the servlet: a callback class that cannot be loaded, a failed
 * template, an unreadable response file and a failed forward, each as text with its kind and correlation id headers and
 * none of the expectation's values, class names or paths; and an unmatched 404 that keeps its empty body.
 */
public class MockServerServletDataPlaneErrorTest {

    private static final String SECRET = "EXPECTATION-SECRET-9c1d";

    private MockServerServlet servlet;
    private File directory;

    @Before
    public void createServlet() throws Exception {
        servlet = new MockServerServlet(configuration().noMatchCorrelationIdEnabled(true));
        directory = Files.createTempDirectory("servlet-data-plane-error").toFile();
    }

    @After
    public void destroy() {
        servlet.destroy();
        directory.delete();
    }

    @Test
    public void shouldAnswerACallbackClassThatCannotBeLoadedWithBadGateway() {
        expect("{\"id\": \"callback-class\", \"httpRequest\": {\"path\": \"/callback-class\"}, \"httpResponseClassCallback\": {\"callbackClass\": \"com.example.hidden.NoSuchCallbackClass\"}}");

        MockHttpServletResponse response = serve("/callback-class");

        assertError(response, 502, "CALLBACK_FAILED", "expectation callback-class matched, but its callback class could not be loaded or created");
        assertThat(body(response), not(containsString("NoSuchCallbackClass")));
    }

    @Test
    public void shouldAnswerAFailedTemplateWithServerError() {
        expect("{\"id\": \"template\", \"httpRequest\": {\"path\": \"/template\"}, \"httpResponseTemplate\": {\"templateType\": \"VELOCITY\", \"template\": \"#set($password = '" + SECRET + "')#set($tail = $request.path.substring(999))\"}}");

        MockHttpServletResponse response = serve("/template");

        assertError(response, 500, "TEMPLATE_FAILED", "expectation template matched, but its VELOCITY response template failed at line 1, column 71");
    }

    @Test
    public void shouldAnswerAnUnreadableResponseFileWithServerError() {
        String missing = new File(directory, "missing-" + SECRET + ".json").getAbsolutePath().replace("\\", "\\\\");
        expect("{\"id\": \"file\", \"httpRequest\": {\"path\": \"/file\"}, \"httpResponse\": {\"body\": {\"type\": \"FILE\", \"filePath\": \"" + missing + "\"}}}");

        MockHttpServletResponse response = serve("/file");

        assertError(response, 500, "INTERNAL_ERROR", "expectation file matched, but its response body file could not be read");
    }

    @Test
    public void shouldAnswerAFailedForwardWithBadGateway() throws Exception {
        int closedPort = PortFactory.findFreePort();
        expect("{\"id\": \"forward\", \"httpRequest\": {\"path\": \"/forward\"}, \"httpForward\": {\"host\": \"127.0.0.1\", \"port\": " + closedPort + "}}");

        MockHttpServletResponse response = serve("/forward");

        assertError(response, 502, "UPSTREAM_FAILED", "expectation forward matched, but its forward failed: upstream refused the connection");
    }

    @Test
    public void shouldKeepTheUnmatchedNotFoundBodyEmpty() {
        MockHttpServletResponse response = serve("/unmatched");

        assertThat(response.getStatus(), is(404));
        assertThat(body(response), is(emptyOrNullString()));
        assertThat(response.getHeader("x-mockserver-error-kind"), is("NO_MATCH"));
        assertThat(response.getHeader("x-mockserver-correlation-id"), not(emptyOrNullString()));
    }

    private void expect(String expectation) {
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/mockserver/expectation");
        request.addHeader("Content-Type", "application/json; charset=utf-8");
        request.setContent(expectation.getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        servlet.service(request, response);
        assertThat(body(response), response.getStatus(), is(201));
    }

    private MockHttpServletResponse serve(String path) {
        MockHttpServletResponse response = new MockHttpServletResponse();
        servlet.service(new MockHttpServletRequest("GET", path), response);
        return response;
    }

    private static String body(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private void assertError(MockHttpServletResponse response, int statusCode, String kind, String firstLine) {
        String body = body(response);
        String correlationId = response.getHeader("x-mockserver-correlation-id");
        assertThat(body, response.getStatus(), is(statusCode));
        assertThat(response.getHeader("x-mockserver-error-kind"), is(kind));
        assertThat(response.getContentType(), startsWith("text/plain"));
        assertThat(correlationId, not(emptyOrNullString()));
        assertThat(body, startsWith(firstLine + "\n"));
        assertThat(body, containsString("\ncorrelation id: " + correlationId + "\n"));
        assertThat(body, containsString("\nkind: " + kind + "\n"));
        assertThat(body, not(containsString(SECRET)));
        assertThat(body, not(containsString("Exception")));
        assertThat(body, not(containsString(directory.getName())));
    }
}
