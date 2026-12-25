package org.mockserver.mock;

import org.junit.Test;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.listeners.MockServerMatcherNotifier.Cause;
import org.mockserver.model.ExpectationStep;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * Every route that stores an expectation (REST, initializer files and classes, extensions, persisted
 * expectations) goes through {@link RequestMatchers#add} or {@link RequestMatchers#update}, so both must
 * validate and prepare an expectation as the REST route does.
 */
public class RequestMatchersPreparationParityTest {

    private static final String NO_RESPONDER = "invalid expectation steps: steps must contain exactly one step with responder=true, but none found";

    private final List<LogEntry> logged = Collections.synchronizedList(new ArrayList<>());

    private RequestMatchers requestMatchers(Configuration configuration) {
        MockServerLogger logger = new MockServerLogger(configuration().logLevel("INFO"), RequestMatchersPreparationParityTest.class) {
            @Override
            public void logEvent(LogEntry logEntry) {
                logged.add(logEntry);
            }
        };
        return new RequestMatchers(configuration, logger, new Scheduler(configuration, logger, true), new WebSocketClientRegistry(configuration, logger));
    }

    private static Expectation invalidSteps(String id) {
        // a webhook step and no responder step
        return new Expectation(request("/" + id)).withId(id).withSteps(ExpectationStep.step().withHttpRequest(request("/webhook")));
    }

    private static List<String> activeIds(RequestMatchers requestMatchers) {
        return requestMatchers.retrieveActiveExpectations(null).stream().map(Expectation::getId).collect(Collectors.toList());
    }

    private List<String> warnings() {
        return logged.stream().filter(entry -> entry.getLogLevel() == Level.WARN).map(LogEntry::getMessage).collect(Collectors.toList());
    }

    @Test
    public void shouldRefuseToAddAnExpectationWithInvalidSteps() {
        RequestMatchers requestMatchers = requestMatchers(configuration());

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> requestMatchers.add(invalidSteps("bad"), Cause.API));

        assertThat(refused.getMessage(), is(NO_RESPONDER));
        assertThat(activeIds(requestMatchers), is(empty()));
    }

    @Test
    public void shouldSkipAnExpectationWithInvalidStepsInABatchAndReturnIt() {
        RequestMatchers requestMatchers = requestMatchers(configuration());
        Expectation bad = invalidSteps("bad");

        List<Expectation> skipped = requestMatchers.update(new Expectation[]{
            new Expectation(request("/one")).withId("one").thenRespond(response("one")),
            bad,
            new Expectation(request("/two")).withId("two").thenRespond(response("two"))
        }, new Cause("initializer.json", Cause.Type.FILE_INITIALISER));

        assertThat(skipped, contains(bad));
        assertThat(activeIds(requestMatchers), contains("one", "two"));
        assertThat(warnings(), hasItem(org.hamcrest.Matchers.allOf(containsString("skipped expectation"), containsString("bad"), containsString("initializer.json"), containsString(NO_RESPONDER))));
        assertThat(requestMatchers.takeSkippedUnbuildableExpectations("initializer.json"), is(true));
    }

    @Test
    public void shouldKeepTheStoredVersionWhenABatchReplacesItWithInvalidSteps() {
        RequestMatchers requestMatchers = requestMatchers(configuration());
        Cause cause = new Cause("initializer.json", Cause.Type.FILE_INITIALISER);
        requestMatchers.update(new Expectation[]{new Expectation(request("/same")).withId("same").thenRespond(response("first"))}, cause);

        List<Expectation> skipped = requestMatchers.update(new Expectation[]{invalidSteps("same")}, cause);

        assertThat(skipped.size(), is(1));
        assertThat(requestMatchers.retrieveActiveExpectations(null).get(0).getHttpResponse().getBodyAsString(), is("first"));
    }

    @Test
    public void shouldAddTheHostOfAnAddedExpectationAsASubjectAlternativeName() {
        Configuration configuration = configuration().sslSubjectAlternativeNameDomains("localhost");
        RequestMatchers requestMatchers = requestMatchers(configuration);

        requestMatchers.add(new Expectation(request("/").withHeader("Host", "added.example.com:8443")).thenRespond(response()), Cause.API);

        assertThat(configuration.sslSubjectAlternativeNameDomains(), hasItem("added.example.com"));
    }

    @Test
    public void shouldAddTheHostOfEachLoadedExpectationButNotOfASkippedOneAsASubjectAlternativeName() {
        Configuration configuration = configuration().sslSubjectAlternativeNameDomains("localhost");
        RequestMatchers requestMatchers = requestMatchers(configuration);

        requestMatchers.update(new Expectation[]{
            new Expectation(request("/").withHeader("Host", "loaded.example.com")).thenRespond(response()),
            new Expectation(request("/").withHeader("Host", "skipped.example.com")).withSteps(ExpectationStep.step().withHttpRequest(request("/webhook")))
        }, new Cause("initializer.json", Cause.Type.FILE_INITIALISER));

        assertThat(configuration.sslSubjectAlternativeNameDomains(), hasItem("loaded.example.com"));
        assertThat(configuration.sslSubjectAlternativeNameDomains(), not(hasItem("skipped.example.com")));
    }
}
