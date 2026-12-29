package org.mockserver.templates.engine;

import org.mockserver.authentication.authorization.ControlPlaneNamespaceBinding;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.slf4j.event.Level;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Which expectation a template renders for, so that while {@code controlPlaneNamespaceMapping} is set an engine binds
 * the {@code scenario} helper only for a template of an expectation with no namespace (an administrator's). Scenario
 * state is shared by every namespace, so a namespaced template never gets it.
 * <p>
 * The code that knows the expectation enters a scope around the engine call, on the thread that renders:
 * <pre>
 * Object scope = TemplateRenderScope.enter(configuration, expectation);
 * try { ... render ... } finally { TemplateRenderScope.exit(scope); }
 * </pre>
 * Fail closed: a render with no scope, or a null expectation, is treated as namespaced. With no mapping set nothing is
 * read or written, so unconfigured rendering is unchanged and allocates nothing.
 */
public final class TemplateRenderScope {

    // the template renders for an expectation with no namespace, or for an administrator's server-side render
    private static final Object GLOBAL = new Object();
    // the namespace's expectation is not known
    private static final Object UNKNOWN = new Object();
    // returned by enter when no mapping is set, so exit leaves the thread alone
    private static final Object NOT_ENTERED = new Object();
    private static final ThreadLocal<Object> CURRENT = new ThreadLocal<>();
    private static final AtomicBoolean REPORTED_UNKNOWN = new AtomicBoolean();

    private TemplateRenderScope() {
    }

    /**
     * @param expectation the expectation whose template is rendered, or null when it is not known
     * @return what {@link #exit(Object)} restores
     */
    public static Object enter(Configuration configuration, Expectation expectation) {
        if (!ControlPlaneNamespaceBinding.configured(configuration)) {
            return NOT_ENTERED;
        }
        return push(expectation == null ? UNKNOWN : expectation.getNamespace() == null ? GLOBAL : expectation.getNamespace());
    }

    /**
     * For a render only a caller that no mapping binds to namespaces can start, such as a template dry run or a load
     * scenario: it renders as an administrator's template.
     *
     * @return what {@link #exit(Object)} restores
     */
    public static Object enterGlobal(Configuration configuration) {
        if (!ControlPlaneNamespaceBinding.configured(configuration)) {
            return NOT_ENTERED;
        }
        return push(GLOBAL);
    }

    /**
     * The scope on this thread, for {@link #reenter(Object)} where a later render for the same expectation runs on
     * another thread; null with no mapping set.
     */
    public static Object capture(Configuration configuration) {
        if (!ControlPlaneNamespaceBinding.configured(configuration)) {
            return null;
        }
        Object current = CURRENT.get();
        return current == null ? UNKNOWN : current;
    }

    /**
     * @param captured what {@link #capture(Configuration)} returned
     * @return what {@link #exit(Object)} restores
     */
    public static Object reenter(Object captured) {
        return captured == null ? NOT_ENTERED : push(captured);
    }

    private static Object push(Object scope) {
        Object previous = CURRENT.get();
        CURRENT.set(scope);
        return previous;
    }

    public static void exit(Object previous) {
        if (previous == NOT_ENTERED) {
            return;
        }
        // set, never remove: removing drops the thread's entry, which the next render would allocate again
        CURRENT.set(previous);
    }

    /**
     * Whether the template now rendering on this thread may use state shared by every namespace. Call only while a
     * mapping is set. The first render whose expectation is not known is logged, at DEBUG.
     */
    public static boolean sharedStateAllowed(MockServerLogger mockServerLogger) {
        Object current = CURRENT.get();
        if (current == GLOBAL) {
            return true;
        }
        if ((current == null || current == UNKNOWN) && mockServerLogger != null && mockServerLogger.isEnabledForInstance(Level.DEBUG) && REPORTED_UNKNOWN.compareAndSet(false, true)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.DEBUG)
                    .setMessageFormat("a template rendered without knowing its expectation's namespace, so it has no scenario helper, as a namespaced template would not, while controlPlaneNamespaceMapping is set")
            );
        }
        return false;
    }
}
