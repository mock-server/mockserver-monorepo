package org.mockserver.error;

import org.junit.Test;
import org.mockserver.server.initialize.ExpectationInitializerException;
import org.mockserver.socket.tls.CertificateConfigurationException;

import java.net.BindException;
import java.util.Collections;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;

public class StartupErrorsTest {

    private static final List<String> NO_SECRETS = Collections.emptyList();

    @Test
    public void shouldNameThePortInUseAndHowToFreeIt() {
        MockServerError error = StartupErrors.describe(
            new RuntimeException("Exception while binding MockServer to port 1080", new BindException("Address already in use")), NO_SECRETS);

        assertThat(error.getKind(), is(ErrorKind.PORT_IN_USE));
        assertThat(error.getMessage(), is("MockServer could not start: port 1080 is already in use"));
        assertThat(error.text(), startsWith("MockServer could not start: port 1080 is already in use\nfix: "));
        assertThat(error.text(), containsString("fix: stop the application using port 1080 (lsof -nP -iTCP:1080 -sTCP:LISTEN finds it)"));
        assertThat(error.text(), containsString("setting: serverPort=1080"));
        assertThat(error.text(), containsString("docs: https://www.mock-server.com/mock_server/errors.html#PORT_IN_USE"));
    }

    @Test
    public void shouldSayAPortThatCannotBeBoundForAnotherReason() {
        MockServerError error = StartupErrors.describe(
            new RuntimeException("Exception while binding MockServer to port 80", new BindException("Permission denied")), NO_SECRETS);

        assertThat(error.getKind(), is(ErrorKind.INVALID_SETTING));
        assertThat(error.getMessage(), is("MockServer could not start: this process is not permitted to bind port 80"));
        assertThat(error.text(), containsString("above 1023"));
    }

    // what the epoll, kqueue and io_uring transports raise, which is an IOException and not a BindException
    @Test
    public void shouldRecogniseARefusedBindFromANativeTransportByItsErrorNumber() {
        String[][] cases = {
            {"bind(..) failed with error(-98): Address already in use", "MockServer could not start: port 1080 is already in use", "PORT_IN_USE"},
            {"bind(..) failed with error(-48): Address already in use", "MockServer could not start: port 1080 is already in use", "PORT_IN_USE"},
            {"bind(..) failed with error(-98): ", "MockServer could not start: port 1080 is already in use", "PORT_IN_USE"},
            {"bind(..) failed: Address already in use", "MockServer could not start: port 1080 is already in use", "PORT_IN_USE"},
            {"bind(..) failed with error(-13): Permission denied", "MockServer could not start: this process is not permitted to bind port 1080", "INVALID_SETTING"},
            {"bind(..) failed with error(-99): Cannot assign requested address", "MockServer could not start: port 1080 could not be bound, as the address to listen on is not one of this machine's", "INVALID_SETTING"},
            {"bind(..) failed with error(-49): Can't assign requested address", "MockServer could not start: port 1080 could not be bound, as the address to listen on is not one of this machine's", "INVALID_SETTING"},
        };
        for (String[] bindCase : cases) {
            MockServerError error = StartupErrors.describe(new RuntimeException("Exception while binding MockServer to port 1080",
                new java.util.concurrent.CompletionException(new java.io.IOException(bindCase[0]))), NO_SECRETS);

            assertThat(bindCase[0], error.getMessage(), is(bindCase[1]));
            assertThat(bindCase[0], error.getKind().name(), is(bindCase[2]));
            assertThat(bindCase[0], error.text(), containsString("setting: serverPort=1080"));
            assertThat(bindCase[0], error.text(), not(containsString("report the problem")));
        }
    }

    @Test
    public void shouldSayAnAddressThatIsNotThisMachinesForAnNioBind() {
        MockServerError error = StartupErrors.describe(
            new RuntimeException("Exception while binding MockServer to port 1080", new BindException("Cannot assign requested address")), NO_SECRETS);

        assertThat(error.getMessage(), is("MockServer could not start: port 1080 could not be bound, as the address to listen on is not one of this machine's"));
        assertThat(error.text(), containsString("fix: set localBoundIP to an address of this machine"));
    }

    @Test
    public void shouldNotTakeAnotherIoFailureForARefusedBind() {
        MockServerError error = StartupErrors.describe(new RuntimeException(new java.io.IOException("read(..) failed with error(-104): Connection reset by peer")), NO_SECRETS);

        assertThat(error.getKind(), is(ErrorKind.INTERNAL_ERROR));
    }

    @Test
    public void shouldSayWhichCertificateCannotBeUsed() {
        MockServerError error = StartupErrors.describe(new IllegalStateException("could not build the TLS context",
            new CertificateConfigurationException("The file '/certs/server.pem' is not a valid PEM-encoded certificate.")), NO_SECRETS);

        assertThat(error.getKind(), is(ErrorKind.INVALID_SETTING));
        assertThat(error.getMessage(), is("MockServer could not start: a TLS certificate or private key could not be used: The file '/certs/server.pem' is not a valid PEM-encoded certificate."));
        assertThat(error.text(), containsString("fix: check that x509CertificatePath and privateKeyPath"));
    }

    @Test
    public void shouldNameTheInitializationFileThatDidNotLoad() {
        MockServerError error = StartupErrors.describe(new RuntimeException(new ExpectationInitializerException("failing startup",
            "JSON file", "expectations.json", new IllegalArgumentException("skipped 1 invalid expectation(s)"))), NO_SECRETS);

        assertThat(error.getKind(), is(ErrorKind.INVALID_EXPECTATION));
        assertThat(error.getMessage(), is("MockServer could not start: the initialization JSON file expectations.json did not load: skipped 1 invalid expectation(s)"));
        assertThat(error.text(), containsString("setting: failOnInitializationError=true"));
    }

    @Test
    public void shouldSayAnInitializationClassThatIsNotOnTheClasspath() {
        MockServerError error = StartupErrors.describe(new RuntimeException(new ExpectationInitializerException("failing startup",
            "class", "com.example.Missing", new ClassNotFoundException("com.example.Missing"))), NO_SECRETS);

        assertThat(error.getMessage(), is("MockServer could not start: the initialization class com.example.Missing did not load: the class com.example.Missing is not on the classpath"));
        assertThat(error.text(), containsString("fix: put the class on the classpath, or correct initializationClass, and start MockServer again"));
    }

    @Test
    public void shouldGiveOnlyTheMessageOfAnErrorInTheHouseFormatAsTheReason() {
        MockServerError malformed = MockServerError.error(ErrorKind.MALFORMED_JSON, "not valid JSON at line 1, column 2: it ends before it is complete").fix("send valid JSON").build();

        String reason = StartupErrors.reason(new IllegalStateException(new MockServerErrorException(malformed)));

        assertThat(reason, is("not valid JSON at line 1, column 2: it ends before it is complete"));
    }

    @Test
    public void shouldLeaveAnOpenApiInitializationFailureItsOwnReport() {
        assertThat(StartupErrors.keepsItsOwnReport(new RuntimeException(new ExpectationInitializerException("failing startup", "OpenAPI file", "spec.yaml", null))), is(true));
        assertThat(StartupErrors.keepsItsOwnReport(new RuntimeException(new ExpectationInitializerException("failing startup", "JSON file", "e.json", null))), is(false));
        assertThat(StartupErrors.keepsItsOwnReport(new RuntimeException("anything else")), is(false));
    }

    @Test
    public void shouldPointAnUnexpectedFailureAtTheDebugLog() {
        MockServerError error = StartupErrors.describe(new RuntimeException("wrapped", new IllegalStateException("the event loop is shut down")), NO_SECRETS);

        assertThat(error.getKind(), is(ErrorKind.INTERNAL_ERROR));
        assertThat(error.getMessage(), is("MockServer could not start: the event loop is shut down"));
        assertThat(error.text(), containsString("-l DEBUG"));
        assertThat("no stack trace", error.text(), not(containsString("\tat ")));
    }

    @Test
    public void shouldNeverShowACredentialSettingsValue() {
        MockServerError error = StartupErrors.describe(new IllegalArgumentException("proxy password sk_live_s3cr3tValue9 is not accepted"),
            Collections.singletonList("sk_live_s3cr3tValue9"));

        assertThat(error.getMessage(), startsWith("MockServer could not start: proxy password "));
        assertThat(error.text(), not(containsString("sk_live_s3cr3tValue9")));
    }

    @Test
    public void shouldDescribeMalformedJsonWithoutQuotingIt() {
        String reason = StartupErrors.reason(new IllegalArgumentException(new com.fasterxml.jackson.core.JsonParseException(null, "Unrecognized token 'sk_live_abc': was expecting ...")));

        assertThat(reason, not(containsString("sk_live_abc")));
    }
}
