package org.mockserver.templates.engine;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;

import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * While a namespace mapping is set, only a render inside the scope of an expectation with no namespace, or a global
 * scope, may use shared state; a namespaced expectation, a null expectation and no scope at all may not. A scope
 * restores the one it replaced, and with no mapping it changes nothing.
 */
public class TemplateRenderScopeTest {

    private final MockServerLogger logger = new MockServerLogger(TemplateRenderScopeTest.class);
    private final Expectation global = new Expectation(request("/g")).thenRespond(response("g"));
    private final Expectation namespaced = new Expectation(request("/n")).withNamespace("payments").thenRespond(response("n"));

    private static Configuration mapped() {
        return configuration().controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments")));
    }

    private boolean allowedWithin(Configuration configuration, Expectation expectation) {
        Object scope = TemplateRenderScope.enter(configuration, expectation);
        try {
            return TemplateRenderScope.sharedStateAllowed(logger);
        } finally {
            TemplateRenderScope.exit(scope);
        }
    }

    @Test
    public void onlyAnExpectationWithNoNamespaceOrAGlobalScopeMayUseSharedState() {
        Configuration configuration = mapped();

        assertThat(allowedWithin(configuration, global), is(true));
        assertThat(allowedWithin(configuration, namespaced), is(false));
        assertThat(allowedWithin(configuration, null), is(false));
        assertThat("no scope", TemplateRenderScope.sharedStateAllowed(logger), is(false));

        Object scope = TemplateRenderScope.enterGlobal(configuration);
        try {
            assertThat(TemplateRenderScope.sharedStateAllowed(logger), is(true));
        } finally {
            TemplateRenderScope.exit(scope);
        }
        assertThat("after the scope", TemplateRenderScope.sharedStateAllowed(logger), is(false));
    }

    @Test
    public void anInnerScopeRestoresTheOuterOne() {
        Configuration configuration = mapped();
        Object outer = TemplateRenderScope.enter(configuration, global);
        try {
            Object inner = TemplateRenderScope.enter(configuration, namespaced);
            try {
                assertThat(TemplateRenderScope.sharedStateAllowed(logger), is(false));
            } finally {
                TemplateRenderScope.exit(inner);
            }
            assertThat(TemplateRenderScope.sharedStateAllowed(logger), is(true));

            Object unknown = TemplateRenderScope.enter(configuration, null);
            try {
                assertThat("an unknown expectation inside a global scope", TemplateRenderScope.sharedStateAllowed(logger), is(false));
            } finally {
                TemplateRenderScope.exit(unknown);
            }
        } finally {
            TemplateRenderScope.exit(outer);
        }
        assertThat(TemplateRenderScope.sharedStateAllowed(logger), is(false));
    }

    @Test
    public void withoutAMappingAScopeChangesNothing() {
        Configuration mapping = mapped();
        Object outer = TemplateRenderScope.enter(mapping, global);
        try {
            Object unmapped = TemplateRenderScope.enter(configuration(), namespaced);
            try {
                assertThat("the unmapped scope did not replace the outer one", TemplateRenderScope.sharedStateAllowed(logger), is(true));
            } finally {
                TemplateRenderScope.exit(unmapped);
            }
            assertThat(TemplateRenderScope.sharedStateAllowed(logger), is(true));
        } finally {
            TemplateRenderScope.exit(outer);
        }
    }

    @Test
    public void aScopeIsPerThread() throws Exception {
        Configuration configuration = mapped();
        Object scope = TemplateRenderScope.enter(configuration, global);
        try {
            boolean[] otherThread = new boolean[1];
            Thread thread = new Thread(() -> otherThread[0] = TemplateRenderScope.sharedStateAllowed(logger));
            thread.start();
            thread.join();
            assertThat(otherThread[0], is(false));
        } finally {
            TemplateRenderScope.exit(scope);
        }
    }
}
