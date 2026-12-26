package org.mockserver.junit.jupiter;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.ClassOrderer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestClassOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.test.TestLoggerExtension;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.core.Is.is;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * Each {@code @Nested} class runs its own {@code afterAll}; the server the enclosing class started must still be
 * running for whichever nested class runs next.
 */
@ExtendWith({
    MockServerExtension.class,
    TestLoggerExtension.class,
})
@TestClassOrder(ClassOrderer.OrderAnnotation.class)
class MockServerExtensionNestedClassTest {

    private static ClientAndServer outerServer;

    @BeforeAll
    static void captureOuterServer(ClientAndServer client) {
        outerServer = client;
    }

    @Nested
    @Order(1)
    class FirstNestedClass {
        @Test
        void usesTheRunningServerOfTheEnclosingClass(ClientAndServer client) throws Exception {
            assertServerIsSharedAndAnswers(client, "/first");
        }
    }

    @Nested
    @Order(2)
    class SecondNestedClass {
        @Test
        void stillHasARunningServerAfterTheFirstNestedClassFinished(ClientAndServer client) throws Exception {
            assertServerIsSharedAndAnswers(client, "/second");
        }
    }

    private static void assertServerIsSharedAndAnswers(ClientAndServer client, String path) throws Exception {
        assertThat(client, is(sameInstance(outerServer)));
        assertThat(client.isRunning(), is(true));
        client.when(request().withPath(path)).respond(response().withBody("answered " + path));

        HttpResponse<String> answer = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build().send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + client.getPort() + path)).timeout(Duration.ofSeconds(10)).build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertThat(answer.statusCode(), is(200));
        assertThat(answer.body(), is("answered " + path));
    }
}
