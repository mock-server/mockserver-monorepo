package org.mockserver.mock.action.http;

import org.mockserver.model.HttpTemplate;
import org.mockserver.templates.engine.TemplateEvaluationException;
import org.mockserver.templates.engine.javascript.JavaScriptEngineUnavailableException;
import org.mockserver.templates.engine.javascript.JavaScriptTemplateTimeoutException;
import org.mockserver.templates.engine.serializer.HttpTemplateOutputDeserializer;
import org.mockserver.templates.engine.velocity.VelocityTemplateTimeoutException;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.apache.commons.lang3.StringUtils.abbreviate;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * A response or forward template that failed to render. It keeps the engine's failure as its cause and
 * message, so the failure is logged as before, and lets the action handler answer the client as a
 * template failure rather than as a request that matched no expectation.
 */
class TemplateFailureException extends RuntimeException {

    static final int MAX_DETAIL_LENGTH = 8192;

    private final String detail;
    private final String summary;
    private final String fix;
    private final boolean accessRefused;

    TemplateFailureException(HttpTemplate.TemplateType templateType, String templateRole, RuntimeException failure) {
        super(failure.getMessage(), failure);
        this.detail = abbreviate(describe(templateType, templateRole) + " template failed: " + engineMessage(failure), MAX_DETAIL_LENGTH);
        String timeout = timeoutMessage(failure);
        int exceeded = timeout == null ? -1 : timeout.indexOf("exceeded");
        int timeoutFixStart = exceeded < 0 ? -1 : timeout.indexOf("; ", exceeded);
        if (timeoutFixStart > exceeded) {
            this.summary = describe(templateType, templateRole) + " template " + timeout.substring(exceeded, timeoutFixStart);
            this.fix = timeout.substring(timeoutFixStart + 2);
        } else if (engineUnavailable(failure)) {
            this.summary = describe(templateType, templateRole) + " template could not run because the GraalJS engine is not on MockServer's classpath";
            this.fix = JavaScriptEngineUnavailableException.FIX;
        } else {
            this.summary = describe(templateType, templateRole) + " template failed" + location(failure);
            this.fix = null;
        }
        this.accessRefused = accessRefused(failure);
    }

    /**
     * A template that rendered, but whose output is not a valid request or response.
     */
    private TemplateFailureException(HttpTemplate.TemplateType templateType, String templateRole, String rendersA, String validationErrors) {
        super(abbreviate(describe(templateType, templateRole) + " template rendered output that is not a valid " + rendersA
            + (isNotBlank(validationErrors) ? ": " + validationErrors : ""), MAX_DETAIL_LENGTH));
        this.detail = getMessage();
        this.summary = describe(templateType, templateRole) + " template rendered output that is not a valid " + rendersA;
        this.fix = null;
        this.accessRefused = false;
    }

    /**
     * Renders a template with {@code render}, failing with this exception if the engine throws or, when
     * {@code invalidOutputIsFailure}, if the output is not a valid {@code rendersA} (otherwise rendered as null).
     */
    static <T> T render(HttpTemplate httpTemplate, String templateRole, String rendersA, boolean invalidOutputIsFailure, Supplier<T> render) {
        AtomicReference<String> validationErrors = new AtomicReference<>();
        T rendered;
        try {
            rendered = invalidOutputIsFailure
                ? HttpTemplateOutputDeserializer.reportingInvalidOutput(reason -> validationErrors.compareAndSet(null, reason), render)
                : render.get();
        } catch (RuntimeException failure) {
            throw new TemplateFailureException(httpTemplate.getTemplateType(), templateRole, failure);
        }
        if (rendered == null && invalidOutputIsFailure) {
            throw new TemplateFailureException(httpTemplate.getTemplateType(), templateRole, rendersA, validationErrors.get());
        }
        return rendered;
    }

    private static String describe(HttpTemplate.TemplateType templateType, String templateRole) {
        return templateType != null ? templateType + " " + templateRole : templateRole;
    }

    /**
     * @return the template failure in {@code failure}'s cause chain, or null
     */
    static TemplateFailureException in(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 10; depth++, cause = cause.getCause()) {
            if (cause instanceof TemplateFailureException templateFailure) {
                return templateFailure;
            }
        }
        return null;
    }

    /**
     * The engine's own message, without the template text and request that the transform-failure wrapper adds,
     * followed by the template line, column and hint when the engine reports them.
     */
    private static String engineMessage(RuntimeException failure) {
        Throwable reported = failure;
        if (!(failure instanceof JavaScriptTemplateTimeoutException) && !(failure instanceof VelocityTemplateTimeoutException) && failure.getCause() != null) {
            reported = failure.getCause();
        }
        StringBuilder message = new StringBuilder(isNotBlank(reported.getMessage()) ? reported.getMessage() : reported.getClass().getSimpleName());
        if (failure instanceof TemplateEvaluationException located) {
            if (located.getLine() != null) {
                message.append('\n').append("at template line ").append(located.getLine());
                if (located.getColumn() != null) {
                    message.append(", column ").append(located.getColumn());
                }
            }
            if (isNotBlank(located.getHint())) {
                message.append('\n').append("hint: ").append(located.getHint());
            }
        }
        return message.toString();
    }

    /**
     * @return a description of the failure for the client, at most {@link #MAX_DETAIL_LENGTH} characters
     */
    String getDetail() {
        return detail;
    }

    /**
     * @return what failed and where in the template, without the engine's message, which can quote the template
     */
    String getSummary() {
        return summary;
    }

    /**
     * @return what to change, when the failure says it without quoting the template (a timeout), or null
     */
    String getFix() {
        return fix;
    }

    /** The message of a template timeout, which MockServer writes and which names the timeout setting, or null. */
    private static String timeoutMessage(RuntimeException failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 10; depth++, cause = cause.getCause()) {
            if (cause instanceof JavaScriptTemplateTimeoutException || cause instanceof VelocityTemplateTimeoutException) {
                return cause.getMessage();
            }
        }
        return null;
    }

    /**
     * @return whether the template was refused access to a server file, a class or shared state, which keeps
     * {@link #getDetail()} as its answer
     */
    boolean isAccessRefused() {
        return accessRefused;
    }

    private static boolean engineUnavailable(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 10; depth++, cause = cause.getCause()) {
            if (cause instanceof JavaScriptEngineUnavailableException) {
                return true;
            }
        }
        return false;
    }

    private static String location(RuntimeException failure) {
        if (failure instanceof TemplateEvaluationException located && located.getLine() != null) {
            return " at line " + located.getLine() + (located.getColumn() != null ? ", column " + located.getColumn() : "");
        }
        return "";
    }

    /**
     * Matches only the refusals the engines write. A TemplateEvaluationException is skipped because its
     * message quotes the template and the request, so request text cannot select the refusal body.
     */
    private static boolean accessRefused(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 10; depth++, cause = cause.getCause()) {
            String message = cause instanceof TemplateEvaluationException ? null : cause.getMessage();
            if (message != null && (message.contains(" while controlPlaneNamespaceMapping is set") || message.startsWith("Found disallowed string"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return the engine's failure to log, or this exception when the template rendered output that is not valid
     */
    Throwable loggedFailure() {
        return getCause() != null ? getCause() : this;
    }
}
