package org.mockserver.templates.engine.javascript;

import static org.apache.commons.lang3.StringUtils.capitalize;

/**
 * A JavaScript template was used but the optional GraalJS engine is not on the classpath. Its message is
 * written by MockServer and never quotes the template, so it is safe to give to the client.
 */
public class JavaScriptEngineUnavailableException extends RuntimeException {

    static final String CAUSE = "JavaScript response templates require the GraalJS engine, which is not on the classpath";
    public static final String FIX = "add the org.graalvm.polyglot:js (or js-community) dependency, or use the Velocity or Mustache template engine";

    public JavaScriptEngineUnavailableException() {
        super(CAUSE + ". " + capitalize(FIX) + ".");
    }
}
