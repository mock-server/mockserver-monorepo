package org.mockserver.persistence;

import org.junit.ClassRule;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.matchers.TimeToLive;
import org.mockserver.matchers.Times;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.state.BlobKeys;
import org.mockserver.state.InMemoryBlobStore;
import org.mockserver.time.FixedTime;
import org.slf4j.event.Level;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThan;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.FORWARDED_REQUEST;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

public class RecordedExpectationFileSystemPersistenceTest {

    @ClassRule
    public static final FixedTime fixedTime = new FixedTime();

    @Test
    public void shouldPersistRecordedExpectationsOnForwardedRequest() throws Exception {
        // given
        File persistedFile = Files.createTempFile("persistedRecordedExpectations", ".json").toFile();
        Configuration configuration = configuration()
            .persistRecordedExpectations(true)
            .persistedRecordedExpectationsPath(persistedFile.getAbsolutePath());
        MockServerLogger logger = new MockServerLogger(configuration, RecordedExpectationFileSystemPersistenceTest.class);
        Scheduler scheduler = new Scheduler(configuration, logger);
        HttpState httpState = new HttpState(configuration, logger, scheduler);
        MockServerEventLog mockServerEventLog = httpState.getMockServerLog();
        RecordedExpectationFileSystemPersistence persistence = null;
        try {
            // when
            persistence = new RecordedExpectationFileSystemPersistence(configuration, logger, mockServerEventLog);
            httpState.log(
                new LogEntry()
                    .setType(FORWARDED_REQUEST)
                    .setHttpRequest(request("/api/first").withMethod("GET"))
                    .setHttpResponse(response().withStatusCode(200).withReasonPhrase("OK").withBody("first response"))
                    .setExpectation(new Expectation(request("/api/first"), Times.once(), TimeToLive.unlimited(), 0).thenRespond(response().withStatusCode(200).withReasonPhrase("OK").withBody("first response")))
            );
            httpState.log(
                new LogEntry()
                    .setType(FORWARDED_REQUEST)
                    .setHttpRequest(request("/api/second").withMethod("POST"))
                    .setHttpResponse(response().withStatusCode(201).withReasonPhrase("Created").withBody("second response"))
                    .setExpectation(new Expectation(request("/api/second"), Times.once(), TimeToLive.unlimited(), 0).thenRespond(response().withStatusCode(201).withReasonPhrase("Created").withBody("second response")))
            );

            // then — persistence is asynchronous (event-log ring buffer ->
            // listener -> file write), so poll for the expected content
            // rather than relying on a fixed sleep, which is flaky on slow or
            // loaded machines.
            String fileContents = awaitFileContents(
                persistedFile, 30_000, "/api/first", "first response", "/api/second", "second response");
            assertThat(fileContents, containsString("/api/first"));
            assertThat(fileContents, containsString("first response"));
            assertThat(fileContents, containsString("/api/second"));
            assertThat(fileContents, containsString("second response"));
        } finally {
            if (persistence != null) {
                persistence.stop();
            }
            httpState.stop();
        }
    }

    @Test
    public void shouldWriteARecordingMadeJustBeforeStopByTheTimeStopReturns() throws Exception {
        // given
        File persistedFile = Files.createTempFile("persistedRecordedExpectations", ".json").toFile();
        Configuration configuration = configuration()
            .persistRecordedExpectations(true)
            .persistedRecordedExpectationsPath(persistedFile.getAbsolutePath());
        MockServerLogger logger = new MockServerLogger(configuration, RecordedExpectationFileSystemPersistenceTest.class);
        Scheduler scheduler = new Scheduler(configuration, logger);
        HttpState httpState = new HttpState(configuration, logger, scheduler);
        try {
            RecordedExpectationFileSystemPersistence persistence = new RecordedExpectationFileSystemPersistence(configuration, logger, httpState.getMockServerLog());
            httpState.log(
                new LogEntry()
                    .setType(FORWARDED_REQUEST)
                    .setHttpRequest(request("/api/last").withMethod("GET"))
                    .setHttpResponse(response().withStatusCode(200).withReasonPhrase("OK").withBody("last response"))
                    .setExpectation(new Expectation(request("/api/last"), Times.once(), TimeToLive.unlimited(), 0).thenRespond(response().withStatusCode(200).withReasonPhrase("OK").withBody("last response")))
            );

            // when - well inside the event log's 250 ms coalescing window
            persistence.stop();

            // then - read once, without waiting
            String fileContents = new String(Files.readAllBytes(persistedFile.toPath()), StandardCharsets.UTF_8);
            assertThat(fileContents, containsString("/api/last"));
            assertThat(fileContents, containsString("last response"));
        } finally {
            httpState.stop();
        }
    }

    @Test
    public void shouldWriteARecordingTheLogReadsAfterTheSchedulerStoppedWithoutHangingStop() throws Exception {
        // given - the servlets stop the scheduler before HttpState, so the log can read an exchange after it stopped
        File persistedFile = Files.createTempFile("persistedRecordedExpectations", ".json").toFile();
        Configuration configuration = configuration()
            .persistRecordedExpectations(true)
            .persistedRecordedExpectationsPath(persistedFile.getAbsolutePath());
        MockServerLogger logger = new MockServerLogger(configuration, RecordedExpectationFileSystemPersistenceTest.class);
        Scheduler scheduler = new Scheduler(configuration, logger);
        HttpState httpState = new HttpState(configuration, logger, scheduler);
        scheduler.shutdown();
        httpState.log(
            new LogEntry()
                .setType(FORWARDED_REQUEST)
                .setHttpRequest(request("/api/after-the-scheduler").withMethod("GET"))
                .setHttpResponse(response().withStatusCode(200).withReasonPhrase("OK").withBody("late response"))
                .setExpectation(new Expectation(request("/api/after-the-scheduler"), Times.once(), TimeToLive.unlimited(), 0).thenRespond(response().withStatusCode(200).withReasonPhrase("OK").withBody("late response")))
        );

        // when
        long start = System.nanoTime();
        httpState.stop();

        // then - no listener ran on the log's own thread and waited there for a read only that thread can serve
        assertThat(NANOSECONDS.toMillis(System.nanoTime() - start), lessThan(20_000L));
        assertThat(new String(Files.readAllBytes(persistedFile.toPath()), StandardCharsets.UTF_8), containsString("/api/after-the-scheduler"));
    }

    @Test
    public void shouldNotRewriteTheFileWhenANotificationWaitingOnTheFinalWriteRunsAfterIt() throws Exception {
        // given - the event log has no persistence of its own, so every write below goes through blobStore
        File persistedFile = Files.createTempFile("persistedRecordedExpectations", ".json").toFile();
        Configuration persistenceConfiguration = configuration()
            .persistRecordedExpectations(true)
            .persistedRecordedExpectationsPath(persistedFile.getAbsolutePath());
        // WARN so no startup log entry arms the coalesced listener timer before it is unregistered
        Configuration configuration = configuration().logLevel(Level.WARN);
        MockServerLogger logger = new MockServerLogger(configuration, RecordedExpectationFileSystemPersistenceTest.class);
        HttpState httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger));
        MockServerEventLog mockServerEventLog = httpState.getMockServerLog();
        CountDownLatch finalWriteEntered = new CountDownLatch(1);
        CountDownLatch releaseFinalWrite = new CountDownLatch(1);
        List<String> writes = new CopyOnWriteArrayList<>();
        InMemoryBlobStore blobStore = new InMemoryBlobStore() {
            @Override
            public void put(String key, byte[] data, Map<String, String> metadata) {
                writes.add(new String(data, StandardCharsets.UTF_8));
                finalWriteEntered.countDown();
                try {
                    releaseFinalWrite.await(30, SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.put(key, data, metadata);
            }
        };
        RecordedExpectationFileSystemPersistence persistence = new RecordedExpectationFileSystemPersistence(persistenceConfiguration, logger, mockServerEventLog, blobStore);
        // notifications are delivered by hand below, so the event log's coalesced ones cannot add writes
        mockServerEventLog.unregisterListener(persistence);
        Thread stopping = new Thread(persistence::stop, "stopping");
        Thread lateNotification = new Thread(() -> persistence.updated(mockServerEventLog), "late-notification");
        try {
            httpState.log(
                new LogEntry()
                    .setType(FORWARDED_REQUEST)
                    .setHttpRequest(request("/api/last").withMethod("GET"))
                    .setHttpResponse(response().withStatusCode(200).withReasonPhrase("OK").withBody("last response"))
                    .setExpectation(new Expectation(request("/api/last"), Times.once(), TimeToLive.unlimited(), 0).thenRespond(response().withStatusCode(200).withReasonPhrase("OK").withBody("last response")))
            );

            // when - a coalesced notification arrives while stop's final write holds the lock
            stopping.start();
            assertThat(finalWriteEntered.await(30, SECONDS), is(true));
            lateNotification.start();
            awaitParked(lateNotification);
            // and the event log is emptied, as MockServerEventLog.stop() does once persistence has stopped
            mockServerEventLog.reset();
            releaseFinalWrite.countDown();
            stopping.join(SECONDS.toMillis(30));
            lateNotification.join(SECONDS.toMillis(30));

            // then - only the final write happened, so the recording made before stop is kept
            assertThat(lateNotification.isAlive(), is(false));
            assertThat(writes, hasSize(1));
            assertThat(writes.get(0), containsString("/api/last"));
            assertThat(new String(blobStore.get(BlobKeys.forPersistedFile(blobStore, persistedFile.toPath())).orElseThrow().getData(), StandardCharsets.UTF_8), containsString("/api/last"));
        } finally {
            releaseFinalWrite.countDown();
            httpState.stop();
        }
    }

    @Test
    public void shouldNotPersistWhenDisabled() throws Exception {
        // given
        File persistedFile = Files.createTempFile("persistedRecordedExpectations", ".json").toFile();
        Configuration configuration = configuration()
            .persistRecordedExpectations(false)
            .persistedRecordedExpectationsPath(persistedFile.getAbsolutePath());
        MockServerLogger logger = new MockServerLogger(configuration, RecordedExpectationFileSystemPersistenceTest.class);
        Scheduler scheduler = new Scheduler(configuration, logger);
        HttpState httpState = new HttpState(configuration, logger, scheduler);
        MockServerEventLog mockServerEventLog = httpState.getMockServerLog();
        RecordedExpectationFileSystemPersistence persistence = null;
        try {
            // when
            persistence = new RecordedExpectationFileSystemPersistence(configuration, logger, mockServerEventLog);
            httpState.log(
                new LogEntry()
                    .setType(FORWARDED_REQUEST)
                    .setHttpRequest(request("/api/test").withMethod("GET"))
                    .setHttpResponse(response().withStatusCode(200).withReasonPhrase("OK"))
                    .setExpectation(new Expectation(request("/api/test"), Times.once(), TimeToLive.unlimited(), 0).thenRespond(response().withStatusCode(200).withReasonPhrase("OK")))
            );
            MILLISECONDS.sleep(1500);

            // then
            String fileContents = new String(Files.readAllBytes(persistedFile.toPath()), StandardCharsets.UTF_8);
            assertThat(fileContents.trim().isEmpty(), is(true));
        } finally {
            if (persistence != null) {
                persistence.stop();
            }
            httpState.stop();
        }
    }

    private static void awaitParked(Thread thread) {
        long deadline = System.nanoTime() + SECONDS.toNanos(30);
        while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TIMED_WAITING) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError(thread.getName() + " never parked, it is " + thread.getState());
            }
            Thread.onSpinWait();
        }
    }

    /**
     * Poll {@code file} until it contains every expected substring, or give up
     * after {@code timeoutMillis}. Persistence is asynchronous (event-log ring
     * buffer -> listener -> file write), so a fixed sleep is inherently flaky;
     * polling returns as soon as the write lands and only times out if it
     * genuinely never does. The last-read contents are returned either way so
     * the caller's assertions produce a readable failure on timeout.
     */
    private static String awaitFileContents(File file, long timeoutMillis, String... expectedSubstrings) throws Exception {
        long deadline = System.nanoTime() + MILLISECONDS.toNanos(timeoutMillis);
        String contents = "";
        while (true) {
            try {
                contents = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            } catch (IOException readWhileBeingWritten) {
                contents = "";
            }
            boolean containsAll = true;
            for (String expected : expectedSubstrings) {
                if (!contents.contains(expected)) {
                    containsAll = false;
                    break;
                }
            }
            if (containsAll || System.nanoTime() >= deadline) {
                return contents;
            }
            MILLISECONDS.sleep(50);
        }
    }
}
