package org.mockserver.mock;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.codec.BodyDecoderEncoder;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;

import java.io.File;
import java.nio.file.Files;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * The import endpoints refuse what they cannot import safely: {@code PUT /mockserver/wsdl} refuses a WSDL with a
 * DOCTYPE, so neither an external entity nor entity expansion is ever processed, and {@code PUT /mockserver/import}
 * serves a templated WireMock body file larger than {@code maxRequestBodySize} from disk instead of inlining it.
 * With default redaction, an imported binary body comes back byte for byte, and JSON sent as binary has its
 * secrets redacted.
 */
public class HttpStateImportFidelityTest {

    private static final String CALCULATOR_WSDL_BODY =
        "<definitions name=\"Calculator\" targetNamespace=\"http://example.com/calc\"\n" +
            "  xmlns:tns=\"http://example.com/calc\" xmlns:soap=\"http://schemas.xmlsoap.org/wsdl/soap/\"\n" +
            "  xmlns=\"http://schemas.xmlsoap.org/wsdl/\">\n" +
            "  <portType name=\"CalcPortType\">\n" +
            "    <operation name=\"Add\"><input message=\"tns:AddReq\"/><output message=\"tns:AddResp\"/></operation>\n" +
            "  </portType>\n" +
            "  <binding name=\"CalcBinding\" type=\"tns:CalcPortType\">\n" +
            "    <soap:binding style=\"document\" transport=\"http://schemas.xmlsoap.org/soap/http\"/>\n" +
            "    <operation name=\"Add\">\n" +
            "      <soap:operation soapAction=\"http://example.com/calc/Add\"/>\n" +
            "      <input><soap:body use=\"literal\"/></input><output><soap:body use=\"literal\"/></output>\n" +
            "    </operation>\n" +
            "  </binding>\n" +
            "  <service name=\"CalculatorService\">\n" +
            "    <port name=\"CalcPort\" binding=\"tns:CalcBinding\">\n" +
            "      <soap:address location=\"http://localhost:8080/%s\"/>\n" +
            "    </port>\n" +
            "  </service>\n" +
            "</definitions>";

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final Configuration configuration = configuration();
    private ScheduledExecutorService schedulerExecutor;
    private HttpState httpState;

    @Before
    public void setUp() {
        Scheduler scheduler = mock(Scheduler.class);
        schedulerExecutor = Executors.newScheduledThreadPool(2);
        when(scheduler.getExecutorService()).thenReturn(schedulerExecutor);
        httpState = new HttpState(configuration, new MockServerLogger(configuration, HttpStateImportFidelityTest.class), scheduler);
    }

    @After
    public void tearDown() {
        if (httpState != null) {
            httpState.stop();
        }
        if (schedulerExecutor != null) {
            schedulerExecutor.shutdownNow();
        }
    }

    @Test
    public void aWsdlWithoutADoctypeCreatesItsExpectations() throws Exception {
        HttpResponse response = handle(request("/mockserver/wsdl").withMethod("PUT")
            .withBody("<?xml version=\"1.0\"?>\n" + String.format(CALCULATOR_WSDL_BODY, "calculator")));

        assertThat(response.getStatusCode(), is(201));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), hasSize(1));
    }

    @Test
    public void aWsdlWithAnExternalEntityIsRefusedAndNothingIsRead() throws Exception {
        File secret = temporaryFolder.newFile("secret.txt");
        Files.writeString(secret.toPath(), "TOP-SECRET-CONTENT");
        String wsdl = "<?xml version=\"1.0\"?>\n" +
            "<!DOCTYPE definitions [ <!ENTITY xxe SYSTEM \"" + secret.toURI() + "\"> ]>\n" +
            String.format(CALCULATOR_WSDL_BODY, "&xxe;");

        HttpResponse response = handle(request("/mockserver/wsdl").withMethod("PUT").withBody(wsdl));

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), containsString("DOCTYPE"));
        assertThat(response.getBodyAsString(), not(containsString("TOP-SECRET-CONTENT")));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), is(empty()));
    }

    @Test
    public void aWsdlWithAnEntityExpansionBombIsRefused() throws Exception {
        StringBuilder entities = new StringBuilder("<!ENTITY lol0 \"lol\">");
        for (int i = 1; i <= 9; i++) {
            entities.append("<!ENTITY lol").append(i).append(" \"")
                .append(("&lol" + (i - 1) + ";").repeat(10)).append("\">");
        }
        String wsdl = "<?xml version=\"1.0\"?>\n<!DOCTYPE definitions [" + entities + "]>\n" +
            String.format(CALCULATOR_WSDL_BODY, "&lol9;");

        HttpResponse response = handle(request("/mockserver/wsdl").withMethod("PUT").withBody(wsdl));

        assertThat(response.getStatusCode(), is(400));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), is(empty()));
    }

    @Test
    public void aTemplatedWireMockBodyFileOverMaxRequestBodySizeIsServedFromDiskWithAWarning() throws Exception {
        configuration.maxRequestBodySize(16);
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "greeting.txt").toPath(), "hello {{request.query.name}}");
        String stub = "{ \"request\": { \"urlPath\": \"/greet\" }," +
            "  \"response\": { \"status\": 200, \"bodyFileName\": \"greeting.txt\", \"transformers\": [ \"response-template\" ] } }";

        HttpResponse response = handle(request("/mockserver/import").withMethod("PUT")
            .withQueryStringParameter("format", "wiremock")
            .withQueryStringParameter("filesDirectory", files.getAbsolutePath())
            .withBody(stub));

        assertThat(response.getStatusCode(), is(201));
        assertThat(response.getBodyAsString(), containsString("larger than the 16-byte maxRequestBodySize"));
        assertThat(response.getBodyAsString(), containsString("\"filePath\""));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), hasSize(1));
    }

    @Test
    public void aLargeBinaryHarBodyImportsByteForByteWithDefaultRedaction() throws Exception {
        byte[] bytes = randomBytes(256 * 1024);
        String har = "{\"log\":{\"version\":\"1.2\",\"entries\":[{\"request\":{\"method\":\"GET\",\"url\":\"https://cdn.example.com/photo.jpg\",\"headers\":[]}," +
            "\"response\":{\"status\":200,\"headers\":[{\"name\":\"Content-Type\",\"value\":\"image/jpeg\"}]," +
            "\"content\":{\"size\":" + bytes.length + ",\"mimeType\":\"image/jpeg\",\"text\":\"" + Base64.getEncoder().encodeToString(bytes) + "\",\"encoding\":\"base64\"}}}]}}";

        HttpResponse response = handle(request("/mockserver/import").withMethod("PUT").withQueryStringParameter("format", "har").withBody(har));

        assertThat(response.getStatusCode(), is(201));
        assertThat(servedBytes(onlyStoredResponse()), is(bytes));
    }

    @Test
    public void aLargeBinaryWireMockBodyImportsByteForByteWithDefaultRedaction() throws Exception {
        byte[] bytes = randomBytes(256 * 1024);
        String stub = "{\"request\":{\"urlPath\":\"/archive.zip\"},\"response\":{\"status\":200,\"headers\":{\"Content-Type\":\"application/octet-stream\"}," +
            "\"base64Body\":\"" + Base64.getEncoder().encodeToString(bytes) + "\"}}";

        HttpResponse response = handle(request("/mockserver/import").withMethod("PUT").withQueryStringParameter("format", "wiremock").withBody(stub));

        assertThat(response.getStatusCode(), is(201));
        assertThat(servedBytes(onlyStoredResponse()), is(bytes));
    }

    @Test
    public void aHarJsonBodySentAsOctetStreamHasItsSecretRedacted() throws Exception {
        String har = "{\"log\":{\"entries\":[{\"request\":{\"method\":\"POST\",\"url\":\"https://auth.example.com/oauth/token\"},\"response\":{\"status\":200," +
            "\"headers\":[{\"name\":\"Content-Type\",\"value\":\"application/octet-stream\"}]," +
            "\"content\":{\"text\":\"" + Base64.getEncoder().encodeToString(TOKEN_JSON.getBytes(UTF_8)) + "\",\"encoding\":\"base64\"}}}]}}";

        HttpResponse response = handle(request("/mockserver/import").withMethod("PUT").withQueryStringParameter("format", "har").withBody(har));

        assertThat(response.getStatusCode(), is(201));
        String served = new String(servedBytes(onlyStoredResponse()), UTF_8);
        assertThat(served, not(containsString("OCTETHUNTER123")));
        assertThat(served, containsString("\"user\":\"bob\""));
    }

    @Test
    public void aWireMockJsonBase64BodySentAsOctetStreamHasItsSecretRedacted() throws Exception {
        String stub = "{\"request\":{\"urlPath\":\"/oauth/token\"},\"response\":{\"status\":200,\"headers\":{\"Content-Type\":\"application/octet-stream\"}," +
            "\"base64Body\":\"" + Base64.getEncoder().encodeToString(TOKEN_JSON.getBytes(UTF_8)) + "\"}}";

        HttpResponse response = handle(request("/mockserver/import").withMethod("PUT").withQueryStringParameter("format", "wiremock").withBody(stub));

        assertThat(response.getStatusCode(), is(201));
        String served = new String(servedBytes(onlyStoredResponse()), UTF_8);
        assertThat(served, not(containsString("OCTETHUNTER123")));
        assertThat(served, containsString("\"user\":\"bob\""));
    }

    private static final String TOKEN_JSON = "{\"access_token\":\"OCTETHUNTER123\",\"user\":\"bob\"}";

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        new Random(20261226L).nextBytes(bytes);
        return bytes;
    }

    private HttpResponse onlyStoredResponse() {
        List<Expectation> stored = httpState.getRequestMatchers().retrieveActiveExpectations(null);
        assertThat(stored, hasSize(1));
        return stored.get(0).getHttpResponse();
    }

    private static byte[] servedBytes(HttpResponse response) {
        ByteBuf buffer = new BodyDecoderEncoder().bodyToByteBuf(response.getBody(), response.getFirstHeader("Content-Type"));
        try {
            return ByteBufUtil.getBytes(buffer);
        } finally {
            buffer.release();
        }
    }

    private HttpResponse handle(HttpRequest request) throws InterruptedException {
        FakeResponseWriter writer = new FakeResponseWriter();
        assertThat(httpState.handle(request, writer, false), is(true));
        writer.await();
        return writer.response;
    }

    private static class FakeResponseWriter extends ResponseWriter {
        volatile HttpResponse response;
        private final CountDownLatch latch = new CountDownLatch(1);

        FakeResponseWriter() {
            super(configuration(), new MockServerLogger());
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            this.response = response;
            latch.countDown();
        }

        void await() throws InterruptedException {
            if (!latch.await(30, SECONDS)) {
                fail("timed out waiting for handler response");
            }
        }
    }
}
