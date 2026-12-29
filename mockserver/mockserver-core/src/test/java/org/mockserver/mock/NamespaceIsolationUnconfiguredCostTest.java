package org.mockserver.mock;

import org.junit.Test;
import org.mockserver.authentication.AuthenticationResult;
import org.mockserver.authentication.authorization.ControlPlaneNamespaceBinding;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.action.http.TemplatedFileBodyRefusalAccess;
import org.mockserver.model.FileBody;
import org.mockserver.model.StringBody;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.templates.engine.TemplateRenderScope;

import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;
import static org.mockserver.testing.AllocationMeasurement.assumeHttpRequestIsNotInstrumented;
import static org.mockserver.testing.AllocationMeasurement.assumeImmutableCollectionsAreNotInstrumented;

/**
 * With no {@code controlPlaneNamespaceMapping} and no {@code maxExpectationsPerNamespace}, the checks they add
 * allocate nothing: binding a caller, asking whether binding is configured (every WebSocket upgrade, and every
 * template render, whose engine reads it), entering a template's render scope, the check of a template's rendered
 * body for a FILE body, the quota check on each expectation add, for an expectation with a namespace and one
 * without, and a PUT batch's reservation.
 */
public class NamespaceIsolationUnconfiguredCostTest {

    private static final int OPERATIONS = 200_000;
    // the least of several measurements: background work can only add bytes, never remove the code's own
    private static final int ATTEMPTS = 3;
    private static volatile Object sink;

    private interface Operation {
        void run();
    }

    private static long leastBytesPerOperation(Operation operation) {
        for (int i = 0; i < OPERATIONS; i++) {
            operation.run();
        }
        long least = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            long before = allocatedBytes();
            for (int i = 0; i < OPERATIONS; i++) {
                operation.run();
            }
            least = Math.min(least, (allocatedBytes() - before) / OPERATIONS);
        }
        return least;
    }

    @Test
    public void bindingACallerWithoutAMappingAllocatesNothing() {
        AuthenticationResult caller = AuthenticationResult.authenticated("caller", "verified-test", Map.of(), Set.of("team-a"));
        Map<String, Set<String>> noMapping = Map.of();

        long bytes = leastBytesPerOperation(() -> sink = ControlPlaneNamespaceBinding.bind(noMapping, caller));

        assumeImmutableCollectionsAreNotInstrumented();
        assertThat("bytes allocated per caller binding without a mapping", bytes, is(0L));
    }

    @Test
    public void askingWhetherBindingIsConfiguredAllocatesNothing() {
        Configuration configuration = configuration();
        MockServerLogger logger = new MockServerLogger(configuration, NamespaceIsolationUnconfiguredCostTest.class);
        HttpState httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        try {
            assertThat(httpState.controlPlaneNamespaceBindingConfigured(), is(false));

            long bytes = leastBytesPerOperation(() -> sink = httpState.controlPlaneNamespaceBindingConfigured());

            assumeImmutableCollectionsAreNotInstrumented();
            assertThat("bytes allocated per namespace-binding check without a mapping", bytes, is(0L));
        } finally {
            httpState.stop();
        }
    }

    @Test
    public void askingWhetherAMappingIsSetForARenderAllocatesNothing() {
        Configuration configuration = configuration();
        assertThat(ControlPlaneNamespaceBinding.configured(configuration), is(false));

        long bytes = leastBytesPerOperation(() -> sink = ControlPlaneNamespaceBinding.configured(configuration));

        assumeImmutableCollectionsAreNotInstrumented();
        assertThat("bytes allocated per render-time mapping check without a mapping", bytes, is(0L));
    }

    @Test
    public void enteringAndLeavingARenderScopeAllocatesNothingWithoutAMapping() {
        Configuration configuration = configuration();
        Expectation namespaced = new Expectation(request("/a")).withId("a").withNamespace("payments").thenRespond(response("a"));

        long bytes = leastBytesPerOperation(() -> TemplateRenderScope.exit(TemplateRenderScope.enter(configuration, namespaced)));
        long unknownBytes = leastBytesPerOperation(() -> TemplateRenderScope.exit(TemplateRenderScope.enter(configuration, null)));

        assumeImmutableCollectionsAreNotInstrumented();
        assertThat("bytes allocated per render scope without a mapping", bytes, is(0L));
        assertThat("bytes allocated per render scope of an unknown expectation without a mapping", unknownBytes, is(0L));
    }

    @Test
    public void checkingARenderedBodyForAFileBodyAllocatesNothingWithoutAMapping() {
        Configuration configuration = configuration();
        StringBody stringBody = StringBody.exact("rendered");
        FileBody fileBody = FileBody.file("/rendered/path.txt");

        long stringBytes = leastBytesPerOperation(() -> TemplatedFileBodyRefusalAccess.refuseIfFileBody(configuration, stringBody));
        long fileBytes = leastBytesPerOperation(() -> TemplatedFileBodyRefusalAccess.refuseIfFileBody(configuration, fileBody));

        assumeImmutableCollectionsAreNotInstrumented();
        assertThat("bytes allocated per rendered-body check of a string body", stringBytes, is(0L));
        assertThat("bytes allocated per rendered-body check of a FILE body without a mapping", fileBytes, is(0L));
    }

    @Test
    public void theQuotaCheckOnAnAddAllocatesNothingWithoutALimit() {
        // real collaborators, not Mockito mocks: a mock can leave JDK classes instrumented for the rest of the JVM
        Configuration configuration = configuration();
        MockServerLogger logger = new MockServerLogger(configuration, NamespaceIsolationUnconfiguredCostTest.class);
        RequestMatchers requestMatchers = new RequestMatchers(configuration, logger, new Scheduler(configuration, logger, true), new WebSocketClientRegistry(configuration, logger));
        Expectation namespaced = new Expectation(request("/a")).withId("a").withNamespace("payments").thenRespond(response("a"));
        Expectation global = new Expectation(request("/g")).withId("g").thenRespond(response("g"));

        java.util.List<Expectation> batch = java.util.List.of(namespaced, global);

        long namespacedBytes = leastBytesPerOperation(() -> requestMatchers.enforceNamespaceQuota(namespaced, null));
        long globalBytes = leastBytesPerOperation(() -> requestMatchers.enforceNamespaceQuota(global, null));
        long reservationBytes = leastBytesPerOperation(() -> {
            try (RequestMatchers.NamespaceQuotaReservation reservation = requestMatchers.reserveNamespaceQuota(batch)) {
                sink = reservation;
            }
        });

        assumeHttpRequestIsNotInstrumented();
        assertThat("bytes allocated per quota check of a namespaced expectation without a limit", namespacedBytes, is(0L));
        assertThat("bytes allocated per quota check of a global expectation", globalBytes, is(0L));
        assertThat("bytes allocated per batch reservation without a limit", reservationBytes, is(0L));
    }
}
