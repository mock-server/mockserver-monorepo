package org.mockserver.mock;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.configuration.Configuration;
import org.mockserver.fixture.FixtureRedactor;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.FileBody;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpRequestAndHttpResponse;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.HttpRequestAndHttpResponseSerializer;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * {@code PUT /mockserver/import} limits the body files redaction reads by the server instance's own
 * {@code maxRequestBodySize}, not the system-wide value.
 */
public class ImportRedactionBodyFileHttpStateTest {

    private static final int LIMIT = 16 * 1024;

    private final Configuration configuration = configuration().maxRequestBodySize(LIMIT);
    private final MockServerLogger logger = new MockServerLogger(configuration, MockServerLogger.class);
    private final HttpRequestAndHttpResponseSerializer serializer = new HttpRequestAndHttpResponseSerializer(logger);
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private ScheduledExecutorService schedulerExecutor;
    private HttpState httpState;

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

    @Before
    public void setUp() {
        Scheduler scheduler = mock(Scheduler.class);
        schedulerExecutor = Executors.newScheduledThreadPool(2);
        when(scheduler.getExecutorService()).thenReturn(schedulerExecutor);
        httpState = new HttpState(configuration, logger, scheduler);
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

    private String ndjsonLine(HttpRequestAndHttpResponse pair) {
        return serializer.serialize(pair).replaceAll("\\s*\\n\\s*", " ").trim();
    }

    private String importRecording(File file) throws Exception {
        String archive = ndjsonLine(new HttpRequestAndHttpResponse()
            .withHttpRequest(request("/a").withMethod("GET"))
            .withHttpResponse(response().withStatusCode(200).withBody(FileBody.file(file.getAbsolutePath()))));
        FakeResponseWriter importWriter = new FakeResponseWriter();
        httpState.handle(request("/mockserver/import").withMethod("PUT").withQueryStringParameter("format", "recording").withBody(archive), importWriter, false);
        importWriter.await();
        assertThat(importWriter.response.getStatusCode(), is(201));
        return importWriter.response.getBodyAsString();
    }

    @Test
    public void aRecordingImportReadsBodyFilesWithinTheInstanceLimit() throws Exception {
        File small = new File(temporaryFolder.getRoot(), "small.json");
        Files.writeString(small.toPath(), json(LIMIT / 2), StandardCharsets.UTF_8);
        File large = new File(temporaryFolder.getRoot(), "large.json");
        Files.writeString(large.toPath(), json(LIMIT * 2), StandardCharsets.UTF_8);

        String smallImport = importRecording(small);
        assertThat(smallImport, containsString(FixtureRedactor.REDACTED_PLACEHOLDER));
        assertThat(smallImport, not(containsString("hunter2")));

        String largeImport = importRecording(large);
        assertThat(largeImport, containsString(FixtureRedactor.UNCHECKED_BODY_FILE_PLACEHOLDER));
        assertThat(largeImport, not(containsString("hunter2")));
    }

    private static String json(int bytes) {
        String prefix = "{\"password\":\"hunter2\",\"filler\":\"";
        return prefix + "x".repeat(bytes - prefix.length() - 2) + "\"}";
    }
}
