package org.mockserver.templates;

import org.apache.commons.lang3.NotImplementedException;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.serialization.model.HttpResponseDTO;
import org.mockserver.templates.engine.TemplateRenderScope;
import org.mockserver.templates.engine.javascript.JavaScriptTemplateEngine;
import org.mockserver.templates.engine.mustache.MustacheTemplateEngine;
import org.mockserver.templates.engine.velocity.VelocityTemplateEngine;

public class ResponseTemplateTester {

    private static final MockServerLogger MOCK_SERVER_LOGGER = new MockServerLogger(ResponseTemplateTester.class);

    // in-process test helpers, called by the user's own code, so each renders as an administrator's template
    public static HttpResponse testMustacheTemplate(String template, HttpRequest request) {
        Configuration configuration = new Configuration();
        Object scope = TemplateRenderScope.enterGlobal(configuration);
        try {
            return new MustacheTemplateEngine(MOCK_SERVER_LOGGER, configuration).executeTemplate(template, request, HttpResponseDTO.class);
        } finally {
            TemplateRenderScope.exit(scope);
        }
    }

    public static HttpResponse testVelocityTemplate(String template, HttpRequest request) {
        Configuration configuration = new Configuration();
        Object scope = TemplateRenderScope.enterGlobal(configuration);
        try {
            return new VelocityTemplateEngine(MOCK_SERVER_LOGGER, configuration).executeTemplate(template, request, HttpResponseDTO.class);
        } finally {
            TemplateRenderScope.exit(scope);
        }
    }

    public static HttpResponse testJavaScriptTemplate(String template, HttpRequest request) {
        if (JavaScriptTemplateEngine.isPolyglotAvailable()) {
            Configuration configuration = new Configuration();
            Object scope = TemplateRenderScope.enterGlobal(configuration);
            try {
                return new JavaScriptTemplateEngine(MOCK_SERVER_LOGGER, configuration).executeTemplate(template, request, HttpResponseDTO.class);
            } finally {
                TemplateRenderScope.exit(scope);
            }
        } else {
            throw new NotImplementedException("No JavaScript engine (GraalVM Polyglot) is available on this JVM");
        }
    }

}
