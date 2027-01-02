package org.mockserver.mock;

import org.junit.After;
import org.junit.Test;
import org.mockserver.authentication.AuthenticationHandler;
import org.mockserver.authentication.AuthenticationResult;
import org.mockserver.authentication.ControlPlaneAuthentication;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ControlPlaneAuthenticationSettings;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * Behaviour of {@code controlPlaneNamespaceMapping}: a caller it binds to namespaces may manage only those namespaces'
 * expectations, is given its only namespace when it names none, and is refused every operation that is not scoped by
 * namespace. Uses instance configuration and leaves auditing off, so no process-wide state is touched.
 */
public class HttpStateNamespaceBindingTest {

    private HttpState httpState;

    private static class CapturingResponseWriter extends ResponseWriter {
        HttpResponse response;

        CapturingResponseWriter() {
            super(configuration(), new MockServerLogger());
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            this.response = response;
        }
    }

    private static Map<String, Set<String>> mapping() {
        Map<String, Set<String>> mapping = new LinkedHashMap<>();
        mapping.put("scope:team-a", Set.of("payments"));
        mapping.put("scope:team-b", Set.of("search"));
        mapping.put("scope:team-c", Set.of("orders", "refunds"));
        mapping.put("scope:platform-admins", Set.of("*"));
        return mapping;
    }

    private void start(Configuration configuration, Set<String> callerScopes) {
        MockServerLogger logger = new MockServerLogger(configuration, HttpStateNamespaceBindingTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        if (callerScopes != null) {
            httpState.setControlPlaneAuthenticationHandler(new AuthenticationHandler() {
                @Override
                public boolean controlPlaneRequestAuthenticated(HttpRequest request) {
                    return true;
                }

                @Override
                public AuthenticationResult authenticate(HttpRequest request) {
                    return AuthenticationResult.authenticated("caller", "verified-test", Map.of(), callerScopes);
                }
            });
        }
        httpState.add(
            new Expectation(request("/a")).withId("payments-1").withNamespace("payments").thenRespond(response("a")),
            new Expectation(request("/b")).withId("search-1").withNamespace("search").thenRespond(response("b")),
            new Expectation(request("/g")).withId("global-1").thenRespond(response("g"))
        );
    }

    private void startBoundAs(String... callerScopes) {
        start(configuration().controlPlaneNamespaceMapping(mapping()), Set.of(callerScopes));
    }

    @After
    public void stop() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    private HttpResponse handle(HttpRequest request) {
        CapturingResponseWriter responseWriter = new CapturingResponseWriter();
        httpState.handle(request, responseWriter, false);
        return responseWriter.response;
    }

    private static HttpRequest putExpectation(String body) {
        return request("/mockserver/expectation").withMethod("PUT").withBody(body);
    }

    private static HttpRequest put(String path) {
        return request(path).withMethod("PUT");
    }

    private Map<String, String> storedNamespaces() {
        return httpState.getRequestMatchers().retrieveActiveExpectations(null).stream()
            .collect(Collectors.toMap(Expectation::getId, expectation -> String.valueOf(expectation.getNamespace())));
    }

    // ---- unconfigured: unchanged ----

    @Test
    public void withoutAMappingEveryOperationBehavesAsBefore() {
        start(configuration(), null);

        assertThat(handle(putExpectation("{\"id\":\"new-1\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}")).getStatusCode(), is(201));
        assertThat(storedNamespaces().get("new-1"), is("null"));
        assertThat(handle(put("/mockserver/verify").withBody("{\"httpRequest\":{\"path\":\"/a\"},\"times\":{\"atLeast\":0}}")).getStatusCode(), is(202));
        assertThat(handle(put("/mockserver/reset")).getStatusCode(), is(200));
        assertThat(storedNamespaces().isEmpty(), is(true));
    }

    @Test
    public void anUnboundCallerKeepsTheFullControlPlane() {
        startBoundAs("platform-admins");

        assertThat(handle(put("/mockserver/retrieve")).getStatusCode(), is(200));
        assertThat(handle(put("/mockserver/verify").withBody("{\"httpRequest\":{\"path\":\"/a\"},\"times\":{\"atLeast\":0}}")).getStatusCode(), is(202));
        assertThat(handle(put("/mockserver/reset")).getStatusCode(), is(200));
        assertThat(storedNamespaces().isEmpty(), is(true));
    }

    // ---- create / update ----

    @Test
    public void aCallerWithOneNamespaceIsGivenItWhenItNamesNone() {
        startBoundAs("team-a");

        HttpResponse response = handle(putExpectation("{\"id\":\"new-1\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}"));

        assertThat(response.getStatusCode(), is(201));
        assertThat(response.getBodyAsString(), containsString("\"namespace\" : \"payments\""));
        assertThat(storedNamespaces().get("new-1"), is("payments"));
    }

    @Test
    public void aCallerMayCreateInANamespaceItNamesThatItIsAllowed() {
        startBoundAs("team-c");

        assertThat(handle(putExpectation("{\"id\":\"new-1\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}").withHeader("X-MockServer-Namespace", "refunds")).getStatusCode(), is(201));
        assertThat(handle(putExpectation("{\"id\":\"new-2\",\"namespace\":\"orders\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}")).getStatusCode(), is(201));

        assertThat(storedNamespaces().get("new-1"), is("refunds"));
        assertThat(storedNamespaces().get("new-2"), is("orders"));
    }

    @Test
    public void aBoundCallerCannotCreateAnExpectationWithNoNamespaceByAnyRoute() {
        // a template of an expectation with no namespace keeps the scenario helper, so none may come from a bound caller
        startBoundAs("team-a");

        assertThat(handle(putExpectation("{\"id\":\"blank-1\",\"namespace\":\"  \",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}")).getStatusCode(), is(201));
        assertThat(storedNamespaces().get("blank-1"), is("payments"));
        Map<String, String> before = storedNamespaces();

        for (HttpRequest request : List.of(
            put("/mockserver/openapi").withBody("{\"specUrlOrPayload\":\"x\"}"),
            put("/mockserver/wsdl").withBody("{}"),
            put("/mockserver/import").withBody("{}"),
            put("/mockserver/pact").withBody("{}"),
            put("/mockserver/pact/import").withBody("{}"),
            put("/mockserver/crud").withBody("{}"),
            put("/mockserver/graphql").withBody("{}"),
            put("/mockserver/asyncapi/http").withBody("{}"),
            put("/mockserver/generateExpectation").withBody("{}"),
            put("/mockserver/recordings/promote").withBody("{}"),
            put("/mockserver/cassettes").withBody("{}"),
            put("/mockserver/loadScenario").withBody("{}"),
            put("/mockserver/template/test").withBody("{}"))) {
            assertThat(request.getPath().getValue(), handle(request).getStatusCode(), is(403));
        }
        assertThat(storedNamespaces(), is(before));
    }

    @Test
    public void aCallerWithSeveralNamespacesMustNameOne() {
        startBoundAs("team-c");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
            () -> handle(putExpectation("{\"id\":\"new-1\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}")));

        assertThat(refused.getMessage(), containsString("X-MockServer-Namespace"));
        assertThat(storedNamespaces().containsKey("new-1"), is(false));
    }

    @Test
    public void anExpectationInAnotherNamespaceIsRefusedAndNothingInTheBatchIsAdded() {
        startBoundAs("team-a");

        HttpResponse response = handle(putExpectation("[" +
            "{\"id\":\"new-1\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}," +
            "{\"id\":\"new-2\",\"namespace\":\"search\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}]"));

        assertThat(response.getStatusCode(), is(403));
        assertThat(response.getBodyAsString(), containsString("controlPlaneNamespaceMapping"));
        assertThat(storedNamespaces().containsKey("new-1"), is(false));
        assertThat(storedNamespaces().containsKey("new-2"), is(false));
    }

    @Test
    public void aRequestNamingAnotherNamespaceIsRefused() {
        startBoundAs("team-a");

        assertThat(handle(putExpectation("{\"id\":\"new-1\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}").withHeader("X-MockServer-Namespace", "search")).getStatusCode(), is(403));
        assertThat(handle(put("/mockserver/clear").withQueryStringParameter("namespace", "search")).getStatusCode(), is(403));
        assertThat(storedNamespaces().containsKey("search-1"), is(true));
    }

    @Test
    public void anotherNamespacesOrAGlobalExpectationCannotBeReplacedById() {
        startBoundAs("team-a");

        assertThat(handle(putExpectation("{\"id\":\"search-1\",\"httpRequest\":{\"path\":\"/hijack\"},\"httpResponse\":{}}")).getStatusCode(), is(403));
        assertThat(handle(putExpectation("{\"id\":\"global-1\",\"httpRequest\":{\"path\":\"/hijack\"},\"httpResponse\":{}}")).getStatusCode(), is(403));
        assertThat(storedNamespaces().get("search-1"), is("search"));
        assertThat(storedNamespaces().get("global-1"), is("null"));
    }

    @Test
    public void aCallerMayReplaceItsOwnExpectationById() {
        startBoundAs("team-a");

        assertThat(handle(putExpectation("{\"id\":\"payments-1\",\"httpRequest\":{\"path\":\"/a2\"},\"httpResponse\":{}}")).getStatusCode(), is(201));
        assertThat(storedNamespaces().get("payments-1"), is("payments"));
    }

    // ---- scenario state, shared by every namespace ----

    @Test
    public void anExpectationUsingScenarioStateIsRefusedNamingTheLimitationButNoOtherNamespace() {
        startBoundAs("team-a");

        for (String body : List.of(
            "{\"id\":\"s-1\",\"scenarioName\":\"flow\",\"scenarioState\":\"Started\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}",
            "{\"id\":\"s-2\",\"scenarioName\":\"flow\",\"newScenarioState\":\"done\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}",
            "{\"id\":\"s-3\",\"capture\":[{\"source\":\"header\",\"expression\":\"X-Token\",\"into\":\"token\"}],\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}")) {
            HttpResponse response = handle(putExpectation(body));
            assertThat(body, response.getStatusCode(), is(403));
            assertThat(body, response.getBodyAsString(), containsString("scenario state, which namespaces do not isolate"));
            assertThat(body, response.getBodyAsString(), containsString("controlPlaneNamespaceMapping"));
            assertThat(body, response.getBodyAsString(), not(containsString("search")));
        }
        assertThat(storedNamespaces().size(), is(3));
    }

    @Test
    public void aTemplateNamingScenarioIsAcceptedAsNoEngineBindsTheScenarioHelperForANamespacedExpectation() {
        startBoundAs("team-a");

        for (String body : List.of(
            "{\"id\":\"s-4\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseTemplate\":{\"templateType\":\"VELOCITY\",\"template\":\"{ 'body': '$scenario.get(\\\"token\\\")' }\"}}",
            "{\"id\":\"s-5\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseTemplate\":{\"templateType\":\"MUSTACHE\",\"template\":\"{ 'body': '{{#scenario.get}}token{{/scenario.get}}' }\"}}",
            "{\"id\":\"s-8\",\"httpRequest\":{\"path\":\"/n\"},\"httpForwardTemplate\":{\"templateType\":\"VELOCITY\",\"template\":\"{ 'path': '/$scenario.get(\\\"token\\\")' }\"}}")) {
            assertThat(body, handle(putExpectation(body)).getStatusCode(), is(201));
        }
        assertThat(storedNamespaces().get("s-5"), is("payments"));
    }

    @Test
    public void aVelocityEvaluateOrAJavaScriptTemplateIsRefused() {
        startBoundAs("team-a");

        for (String body : List.of(
            "{\"id\":\"s-6\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseTemplate\":{\"templateType\":\"VELOCITY\",\"template\":\"#set($d='$')#evaluate(\\\"${d}sce${n}.get('token')\\\")\"}}",
            "{\"id\":\"s-7\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseTemplate\":{\"templateType\":\"javascript\",\"template\":\"return { body: this['sce' + 'nario'].get('token') };\"}}")) {
            HttpResponse response = handle(putExpectation(body));
            assertThat(body, response.getStatusCode(), is(403));
            assertThat(body, response.getBodyAsString(), containsString(body.contains("s-6") ? "#evaluate" : "JavaScript template"));
            assertThat(body, response.getBodyAsString(), not(containsString("search")));
        }
        assertThat(storedNamespaces().size(), is(3));
    }

    @Test
    public void aTemplateThatUsesNoScenarioStateIsAccepted() {
        startBoundAs("team-a");

        assertThat(handle(putExpectation("{\"id\":\"t-1\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseTemplate\":{\"templateType\":\"VELOCITY\",\"template\":\"{ 'body': '$request.path' }\"}}")).getStatusCode(), is(201));
        assertThat(storedNamespaces().get("t-1"), is("payments"));
    }

    @Test
    public void anUnboundCallerMayStillUseScenarioState() {
        startBoundAs("platform-admins");

        assertThat(handle(putExpectation("{\"id\":\"s-1\",\"namespace\":\"payments\",\"scenarioName\":\"flow\",\"newScenarioState\":\"done\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}")).getStatusCode(), is(201));
    }

    // ---- server files, classes, callbacks and other templates, which namespaces do not isolate ----

    @Test
    public void anExpectationReachingServerFilesClassesCallbacksOrOtherTemplatesIsRefused() {
        startBoundAs("team-a");

        for (String body : List.of(
            "{\"id\":\"r-1\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseTemplate\":{\"templateType\":\"VELOCITY\",\"template\":\"#include('t0')\"}}",
            "{\"id\":\"r-2\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseTemplate\":{\"templateType\":\"VELOCITY\",\"template\":\"#{parse}('t0')\"}}",
            "{\"id\":\"r-3\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{},\"rateLimit\":{\"name\":\"team-b-bucket\",\"limit\":1,\"windowMillis\":60000}}",
            "{\"id\":\"r-4\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{\"body\":{\"type\":\"FILE\",\"filePath\":\"persistedExpectations.json\"}}}",
            "{\"id\":\"r-5\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseTemplate\":{\"templateType\":\"MUSTACHE\",\"templateFile\":\"ca.key\"}}",
            "{\"id\":\"r-6\",\"httpRequest\":{\"path\":\"/n\",\"body\":{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":{\"$ref\":\"file:///etc/x.json\"}}},\"httpResponse\":{}}",
            "{\"id\":\"r-7\",\"httpRequest\":{\"specUrlOrPayload\":\"/etc/spec.json\",\"operationId\":\"o\"},\"httpResponse\":{}}",
            "{\"id\":\"r-8\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseClassCallback\":{\"callbackClass\":\"org.example.Callback\"}}",
            "{\"id\":\"r-9\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseObjectCallback\":{\"clientId\":\"another-teams-client\"}}",
            "{\"id\":\"r-10\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{},\"afterActions\":[{\"httpObjectCallback\":{\"clientId\":\"another-teams-client\"}}]}",
            "{\"id\":\"r-11\",\"httpRequest\":{\"path\":\"/n\",\"body\":{\"type\":\"WASM\",\"moduleName\":\"m\"}},\"httpResponse\":{}}",
            "{\"id\":\"r-12\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{},\"httpChaos\":{\"quotaName\":\"q\",\"quotaLimit\":1,\"quotaWindowMillis\":1000}}",
            "{\"id\":\"r-13\",\"httpRequest\":{\"path\":\"/n\",\"body\":{\"type\":\"XML_SCHEMA\",\"xmlSchema\":\"/etc/secret.yaml\"}},\"httpResponse\":{}}")) {
            HttpResponse response = handle(putExpectation(body));
            assertThat(body, response.getStatusCode(), is(403));
            assertThat(body, response.getBodyAsString(), containsString("server files, classes, callbacks, named counters or templates, which namespaces do not isolate"));
            assertThat(body, response.getBodyAsString(), containsString("controlPlaneNamespaceMapping"));
        }
        assertThat(storedNamespaces().size(), is(3));
    }

    @Test
    public void anExpectationThatCannotBeInspectedIsRefused() {
        startBoundAs("team-a");

        HttpResponse malformed = handle(putExpectation("{\"id\":\"r-1\",\"httpRequest\":{\"path\":\"/n\"},"));
        // a JSON schema given as a file path is refused from the raw body, before it is read
        HttpResponse schemaPath = handle(putExpectation("{\"id\":\"r-2\",\"httpRequest\":{\"path\":\"/n\",\"body\":{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":\"/etc/x.json\"}},\"httpResponse\":{}}"));

        assertThat(malformed.getStatusCode(), is(403));
        assertThat(malformed.getBodyAsString(), containsString("could not be inspected"));
        assertThat(schemaPath.getStatusCode(), is(403));
        assertThat(schemaPath.getBodyAsString(), containsString("a schema that is not given inline"));
        assertThat(storedNamespaces().containsKey("r-1") || storedNamespaces().containsKey("r-2"), is(false));
    }

    @Test
    public void aTemplateUsingAToolReadIsStoredBecauseTheEngineRefusesTheReadWhenItRenders() {
        startBoundAs("team-a");

        HttpResponse response = handle(putExpectation("{\"id\":\"r-1\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseTemplate\":{\"templateType\":\"VELOCITY\",\"template\":\"{ 'body': '$json.getResourceString(\\\"ca.key\\\")' }\"}}"));

        assertThat(response.getStatusCode(), is(201));
        assertThat(storedNamespaces().get("r-1"), is("payments"));
    }

    @Test
    public void anOpenApiSpecOrSchemaLocationIsRefusedBeforeItIsReadOrFetched() throws Exception {
        startBoundAs("team-a");
        java.nio.file.Path secret = java.nio.file.Files.createTempFile("namespace-binding", ".yaml");
        java.nio.file.Path validSpec = java.nio.file.Files.createTempFile("namespace-binding-spec", ".json");
        try (java.net.ServerSocket listener = new java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))) {
            java.nio.file.Files.writeString(secret, "TOP-SECRET-SPEC-CONTENT: true\n");
            java.nio.file.Files.writeString(validSpec, "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"TOP-SECRET-TITLE\",\"version\":\"1\"},\"paths\":{\"/p\":{\"get\":{\"operationId\":\"o\",\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}");
            java.util.concurrent.atomic.AtomicInteger connections = new java.util.concurrent.atomic.AtomicInteger();
            Thread acceptor = new Thread(() -> {
                while (!listener.isClosed()) {
                    try (java.net.Socket ignored = listener.accept()) {
                        connections.incrementAndGet();
                    } catch (java.io.IOException closed) {
                        return;
                    }
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();
            String url = "http://127.0.0.1:" + listener.getLocalPort() + "/spec.yaml";

            for (String shape : List.of(
                "[{\"specUrlOrPayload\":\"%s\"}]",
                "{\"SpecUrlOrPayload\":\"%s\",\"operationsAndResponses\":{}}",
                "{\"id\":\"r-1\",\"httpRequest\":{\"specUrlOrPayload\":\"%s\",\"operationId\":\"o\"},\"httpResponse\":{}}",
                "{\"id\":\"r-2\",\"httpRequest\":{\"path\":\"/n\",\"body\":{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":\"%s\"}},\"httpResponse\":{}}")) {
                List<HttpResponse> responses = new java.util.ArrayList<>();
                for (String location : List.of("/no/such/file.yaml", secret.toString(), validSpec.toString(), url)) {
                    responses.add(handle(putExpectation(String.format(shape, location))));
                }
                for (HttpResponse response : responses) {
                    assertThat(shape, response.getStatusCode(), is(403));
                    assertThat(shape, response.getBodyAsString(), is(responses.get(0).getBodyAsString()));
                    assertThat(shape, response.getBodyAsString(), not(containsString("TOP-SECRET")));
                }
            }
            for (HttpRequest request : List.of(
                put("/mockserver/clear").withBody("{\"specUrlOrPayload\":\"" + url + "\",\"operationId\":\"o\"}"),
                put("/mockserver/retrieve").withQueryStringParameter("type", "active_expectations").withBody("{\"specUrlOrPayload\":\"" + url + "\",\"operationId\":\"o\"}"))) {
                assertThat(request.getPath().getValue(), handle(request).getStatusCode(), is(403));
            }

            // a connection the server made would already have been accepted; one more accept proves the listener is live
            try (java.net.Socket probe = new java.net.Socket("127.0.0.1", listener.getLocalPort())) {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (connections.get() < 1 && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
            }
            assertThat(connections.get(), is(1));
            assertThat(storedNamespaces().size(), is(3));
        } finally {
            java.nio.file.Files.deleteIfExists(secret);
            java.nio.file.Files.deleteIfExists(validSpec);
        }
    }

    @Test
    public void aVelocityTemplateIsRefusedOnlyWhenClassLoadingIsAllowed() {
        String velocity = "{\"id\":\"r-1\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseTemplate\":{\"templateType\":\"VELOCITY\",\"template\":\"{ 'body': '$request.path' }\"}}";
        start(configuration().controlPlaneNamespaceMapping(mapping()).velocityDisallowClassLoading(false), Set.of("team-a"));

        HttpResponse refused = handle(putExpectation(velocity));
        assertThat(refused.getStatusCode(), is(403));
        assertThat(refused.getBodyAsString(), containsString("a Velocity template, which can load any class while velocityDisallowClassLoading is false"));
        assertThat(handle(putExpectation("{\"id\":\"r-2\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseTemplate\":{\"templateType\":\"MUSTACHE\",\"template\":\"{ 'body': '{{request.path}}' }\"}}")).getStatusCode(), is(201));
        httpState.stop();

        startBoundAs("team-a");
        assertThat(handle(putExpectation(velocity)).getStatusCode(), is(201));
    }

    @Test
    public void anUnboundCallerMayStillReachServerFilesAndCallbacks() {
        startBoundAs("platform-admins");

        assertThat(handle(putExpectation("{\"id\":\"r-1\",\"namespace\":\"payments\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{\"body\":{\"type\":\"FILE\",\"filePath\":\"/etc/hosts\"}}}")).getStatusCode(), is(201));
        assertThat(handle(putExpectation("{\"id\":\"r-2\",\"namespace\":\"payments\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseTemplate\":{\"templateType\":\"VELOCITY\",\"template\":\"#parse('t0')\"}}")).getStatusCode(), is(201));
        assertThat(handle(putExpectation("{\"id\":\"r-3\",\"namespace\":\"payments\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponseObjectCallback\":{\"clientId\":\"c\"}}")).getStatusCode(), is(201));
    }

    // ---- clear / reset ----

    @Test
    public void clearRemovesOnlyTheCallersNamespace() {
        startBoundAs("team-a");

        assertThat(handle(put("/mockserver/clear")).getStatusCode(), is(200));

        assertThat(storedNamespaces().keySet(), containsInAnyOrder("search-1", "global-1"));
    }

    @Test
    public void clearByIdAnswersAnIdOutsideTheCallersNamespaceAsOneThatDoesNotExist() {
        startBoundAs("team-a");

        for (String id : List.of("search-1", "global-1", "does-not-exist")) {
            IllegalArgumentException refused = assertThrows(id, IllegalArgumentException.class, () -> handle(put("/mockserver/clear").withBody("{\"id\":\"" + id + "\"}")));
            assertThat(refused.getMessage(), startsWith("no expectation is active with this id"));
        }

        assertThat(storedNamespaces().keySet(), containsInAnyOrder("payments-1", "search-1", "global-1"));
        assertThat(handle(put("/mockserver/clear").withBody("{\"id\":\"payments-1\"}")).getStatusCode(), is(200));
        assertThat(storedNamespaces().keySet(), containsInAnyOrder("search-1", "global-1"));
    }

    @Test
    public void clearingTheLogIsRefused() {
        startBoundAs("team-a");

        assertThat(handle(put("/mockserver/clear").withQueryStringParameter("type", "log")).getStatusCode(), is(403));
    }

    @Test
    public void resetClearsOnlyTheCallersNamespace() {
        startBoundAs("team-a");

        assertThat(handle(put("/mockserver/reset")).getStatusCode(), is(200));

        assertThat(storedNamespaces().keySet(), containsInAnyOrder("search-1", "global-1"));
    }

    // ---- retrieve / verify / everything else ----

    @Test
    public void retrieveOfActiveExpectationsShowsOnlyTheCallersNamespace() {
        startBoundAs("team-a");

        HttpResponse response = handle(put("/mockserver/retrieve").withQueryStringParameter("type", "active_expectations"));

        assertThat(response.getStatusCode(), is(200));
        assertThat(response.getBodyAsString(), containsString("payments-1"));
        assertThat(response.getBodyAsString(), not(containsString("global-1")));
        assertThat(response.getBodyAsString(), not(containsString("search-1")));
    }

    @Test
    public void retrieveByIdAnswersAnIdOutsideTheCallersNamespaceAsOneThatDoesNotExist() {
        startBoundAs("team-a");

        for (String id : List.of("search-1", "global-1", "does-not-exist")) {
            IllegalArgumentException refused = assertThrows(id, IllegalArgumentException.class,
                () -> handle(put("/mockserver/retrieve").withQueryStringParameter("type", "active_expectations").withBody("{\"id\":\"" + id + "\"}")));
            assertThat(refused.getMessage(), startsWith("no expectation is active with this id"));
        }
        assertThat(handle(put("/mockserver/retrieve").withQueryStringParameter("type", "active_expectations").withBody("{\"id\":\"payments-1\"}")).getBodyAsString(), containsString("payments-1"));
    }

    @Test
    public void readingTheRequestLogIsRefused() {
        startBoundAs("team-a");

        assertThat(handle(put("/mockserver/retrieve")).getStatusCode(), is(403));
        assertThat(handle(put("/mockserver/retrieve").withQueryStringParameter("type", "logs")).getStatusCode(), is(403));
        assertThat(handle(put("/mockserver/verify").withBody("{\"httpRequest\":{\"path\":\"/a\"}}")).getStatusCode(), is(403));
        assertThat(handle(put("/mockserver/verifySequence").withBody("{\"httpRequests\":[{\"path\":\"/a\"}]}")).getStatusCode(), is(403));
    }

    @Test
    public void armingRecordAndForwardIsRefused() {
        startBoundAs("team-a");

        assertThat(handle(put("/mockserver/retrieve").withQueryStringParameter("type", "active_expectations").withQueryStringParameter("forwardUnmatchedTo", "http://upstream.example")).getStatusCode(), is(403));
    }

    @Test
    public void everyOperationNotScopedByNamespaceIsRefused() {
        startBoundAs("team-a");

        for (HttpRequest request : List.of(
            put("/mockserver/mode").withBody("{\"mode\":\"SPY\"}"),
            put("/mockserver/openapi").withBody("{\"specUrlOrPayload\":\"x\"}"),
            put("/mockserver/clock").withBody("{}"),
            request("/mockserver/drift").withMethod("GET"))) {
            HttpResponse response = handle(request);
            assertThat(request.getPath().getValue(), response.getStatusCode(), is(403));
            assertThat(response.getBodyAsString(), containsString("controlPlaneNamespaceMapping"));
        }
        assertThat(storedNamespaces().size(), is(3));
    }

    @Test
    public void aCallerNoEntryMatchesIsRefusedEverything() {
        startBoundAs("viewers");

        assertThat(handle(putExpectation("{\"id\":\"new-1\",\"namespace\":\"payments\",\"httpRequest\":{\"path\":\"/n\"},\"httpResponse\":{}}")).getStatusCode(), is(403));
        assertThat(handle(put("/mockserver/reset")).getStatusCode(), is(403));
        assertThat(storedNamespaces().size(), is(3));
    }

    @Test
    public void aMappingWithoutControlPlaneAuthenticationRefusesEveryCaller() {
        start(configuration().controlPlaneNamespaceMapping(mapping()), null);

        assertThat(handle(put("/mockserver/reset")).getStatusCode(), is(403));
        assertThat(storedNamespaces().size(), is(3));
    }

    // ---- other entry points ----

    @Test
    public void thePublicDecisionRefusesABoundCallerEveryWebSocket() {
        startBoundAs("team-a");

        for (String path : List.of("/_mockserver_ui_websocket", "/_mockserver_callback_websocket")) {
            HttpState.ControlPlaneAuthDecision decision = httpState.evaluateControlPlaneAuthentication(request(path));
            assertThat(path, decision.outcome(), is(HttpState.ControlPlaneAuthOutcome.FORBIDDEN));
            assertThat(path, decision.clientSafeMessage(), containsString("controlPlaneNamespaceMapping"));
        }
    }

    @Test
    public void mcpToolsAreRefusedForABoundCallerOnly() {
        startBoundAs("team-a");
        ControlPlaneAuthenticationSettings settings = httpState.controlPlaneAuthenticationSettings();

        assertThat(httpState.controlPlaneToolAuthorized(ControlPlaneAuthentication.of(settings,
            AuthenticationResult.authenticated("caller", "verified-test", Map.of(), Set.of("team-a"))), true, "retrieve_expectations"), is(false));
        assertThat(httpState.controlPlaneToolAuthorized(settings, Set.of("team-a"), true, "retrieve_expectations"), is(false));
        assertThat(httpState.controlPlaneToolAuthorized(ControlPlaneAuthentication.of(settings,
            AuthenticationResult.authenticated("caller", "verified-test", Map.of(), Set.of("platform-admins"))), false, "create_expectation"), is(true));
        assertThat(httpState.controlPlaneNamespaceBound(ControlPlaneAuthentication.of(settings,
            AuthenticationResult.authenticated("caller", "verified-test", Map.of(), Set.of("team-a"))), "resource mockserver://requests"), is(true));
        assertThat(httpState.controlPlaneNamespaceBound(ControlPlaneAuthentication.of(settings,
            AuthenticationResult.authenticated("caller", "verified-test", Map.of(), Set.of("platform-admins"))), "resource mockserver://requests"), is(false));
    }

    @Test
    public void aMalformedMappingRefusesEveryRequestAndIsLoggedOncePerSnapshot() {
        Configuration configuration = configuration();
        List<String> errors = new java.util.concurrent.CopyOnWriteArrayList<>();
        MockServerLogger logger = new MockServerLogger(configuration, HttpStateNamespaceBindingTest.class) {
            @Override
            public void logEvent(org.mockserver.log.model.LogEntry logEntry) {
                if (logEntry.getLogLevel() == org.slf4j.event.Level.ERROR && String.valueOf(logEntry.getMessageFormat()).startsWith("refusing every control plane request")) {
                    errors.add(logEntry.getMessage());
                }
                super.logEvent(logEntry);
            }
        };
        ControlPlaneAuthenticationSettings first = org.mockserver.configuration.MalformedNamespaceMappingSettings.create();
        ControlPlaneAuthenticationSettings[] current = {first};
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true)) {
            @Override
            public ControlPlaneAuthenticationSettings controlPlaneAuthenticationSettings() {
                return current[0];
            }
        };

        for (int i = 0; i < 3; i++) {
            assertThat(handle(put("/mockserver/clear")).getStatusCode(), is(403));
        }
        assertThat(errors.size(), is(1));
        assertThat(errors.get(0), containsString("controlPlaneNamespaceMapping"));

        current[0] = org.mockserver.configuration.MalformedNamespaceMappingSettings.create();
        assertThat(handle(put("/mockserver/clear")).getStatusCode(), is(403));
        assertThat(errors.size(), is(2));
    }

    @Test
    public void anUnconfiguredServerReturnsTheSharedAllowedDecision() {
        start(configuration(), null);

        HttpState.ControlPlaneAuthDecision first = httpState.evaluateControlPlaneAuthentication(request("/mockserver/reset"));
        HttpState.ControlPlaneAuthDecision second = httpState.evaluateControlPlaneAuthentication(request("/mockserver/clear"));

        assertThat(first.isAllowed(), is(true));
        assertThat(first == second, is(true));
        assertThat(first.namespaceBinding().isRestricted(), is(false));
        assertThat(first.principalIdentity(), nullValue());
    }
}
