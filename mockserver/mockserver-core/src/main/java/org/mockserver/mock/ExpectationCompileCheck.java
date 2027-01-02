package org.mockserver.mock;

import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.model.HttpOverrideForwardedRequest;
import org.mockserver.model.HttpRequestModifier;
import org.mockserver.model.HttpTemplate;
import org.mockserver.model.PathModifier;
import org.mockserver.templates.engine.TemplateSyntaxProblem;
import org.mockserver.templates.engine.javascript.JavaScriptTemplateEngine;
import org.mockserver.templates.engine.mustache.MustacheTemplateEngine;
import org.mockserver.templates.engine.velocity.VelocityTemplateEngine;
import org.mockserver.validator.SchemaProblem;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.regex.PatternSyntaxException;

/**
 * Refuses, when it is saved, an expectation whose action can never work: an inline template that does not parse, or a
 * forwarded request's path modifier whose regex does not compile. Each would fail on every request it matched. What
 * might work later, such as a callback class added to the classpath afterwards, only warns, through
 * {@link ExpectationLinter}. Templates are only parsed, never rendered, so saving runs nothing in them.
 */
public final class ExpectationCompileCheck {

    private static final int MAX_REPORTED = 25;

    private ExpectationCompileCheck() {
    }

    /**
     * @throws MockServerErrorException when {@code expectation} holds an action that can never work
     */
    public static void check(Expectation expectation) {
        checkAll(new Expectation[]{expectation});
    }

    /**
     * Checks every expectation of one request before any is saved, so one that can never work refuses them all.
     *
     * @throws MockServerErrorException when any of {@code expectations} holds an action that can never work
     */
    public static void checkAll(Expectation... expectations) {
        List<SchemaProblem> problems = new ArrayList<>();
        int found = 0;
        int refused = 0;
        for (int i = 0; i < expectations.length; i++) {
            Expectation expectation = expectations[i];
            if (expectation == null) {
                continue;
            }
            String location = expectations.length > 1 ? "$[" + i + "]" : "$";
            String pointer = expectations.length > 1 ? "/" + i : "";
            int before = found;
            found += template(problems, location, pointer, "httpResponseTemplate", expectation.getHttpResponseTemplate(), false);
            found += template(problems, location, pointer, "httpForwardTemplate", expectation.getHttpForwardTemplate(), false);
            HttpOverrideForwardedRequest override = expectation.getHttpOverrideForwardedRequest();
            if (override != null) {
                found += template(problems, location, pointer, "httpOverrideForwardedRequest/responseTemplate", override.getResponseTemplate(), true);
                found += pathModifier(problems, location, pointer, override.getRequestModifier());
            }
            if (found > before) {
                refused++;
            }
        }
        if (found > 0) {
            String summary = expectations.length > 1
                ? "none of the " + expectations.length + " expectations was saved, because " + refused + " can never work as written"
                : "the expectation was not saved, because it can never work as written";
            throw new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_EXPECTATION, summary)
                .problems(problems)
                .problemsNotShown(found - problems.size())
                .build());
        }
    }

    // field: the JSON pointer path under the expectation, such as httpForwardTemplate or httpOverrideForwardedRequest/responseTemplate
    private static int template(List<SchemaProblem> problems, String location, String pointer, String field, HttpTemplate template, boolean includeResponse) {
        // only an inline template: one read from a file is checked when it is rendered, as before
        if (template == null || template.getTemplate() == null || template.getTemplate().isBlank() || template.getTemplateType() == null) {
            return 0;
        }
        TemplateSyntaxProblem syntaxProblem = syntaxProblem(template.getTemplateType(), template.getTemplate(), includeResponse);
        String engine;
        String hint;
        switch (template.getTemplateType()) {
            case VELOCITY:
                engine = "Velocity";
                hint = "each #if, #foreach, #macro and #define needs its #end, and each ${...} and (...) its closing bracket";
                break;
            case MUSTACHE:
                engine = "Mustache";
                hint = "each {{#name}} and {{^name}} needs a matching {{/name}}, and each tag its closing }}";
                break;
            case JAVASCRIPT:
                engine = "JavaScript";
                hint = "the template is the body of function handle(request" + (includeResponse ? ", response" : "") + "), so it must be statements that return the result, with every bracket closed";
                break;
            default:
                return 0;
        }
        if (syntaxProblem == null) {
            return 0;
        }
        add(problems, SchemaProblem.problem(SchemaProblem.Kind.OTHER, "the " + engine + " template does not parse" + syntaxProblem.where())
            .location(location + "." + field.replace('/', '.') + ".template")
            .pointer(pointer + "/" + field + "/template")
            .hint(hint)
            .build());
        return 1;
    }

    // a batch is checked before it is saved and each entry again as it is added, and a file reload saves the same
    // templates again, so each verdict is kept while its template is; weak keys, so a dropped template takes its verdict
    private static final Map<String, Verdict> VERDICTS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final int MAX_VERDICTS = 10_000;

    private record Verdict(HttpTemplate.TemplateType type, boolean includeResponse, TemplateSyntaxProblem problem) {
    }

    private static TemplateSyntaxProblem syntaxProblem(HttpTemplate.TemplateType type, String template, boolean includeResponse) {
        Verdict verdict = VERDICTS.get(template);
        if (verdict != null && verdict.type() == type && verdict.includeResponse() == includeResponse) {
            return verdict.problem();
        }
        TemplateSyntaxProblem problem;
        switch (type) {
            case VELOCITY:
                problem = VelocityTemplateEngine.syntaxProblem(template);
                break;
            case MUSTACHE:
                problem = MustacheTemplateEngine.syntaxProblem(template);
                break;
            case JAVASCRIPT:
                problem = JavaScriptTemplateEngine.syntaxProblem(template, includeResponse);
                break;
            default:
                return null;
        }
        synchronized (VERDICTS) {
            if (VERDICTS.size() >= MAX_VERDICTS) {
                VERDICTS.clear();
            }
            VERDICTS.put(template, new Verdict(type, includeResponse, problem));
        }
        return problem;
    }

    private static int pathModifier(List<SchemaProblem> problems, String location, String pointer, HttpRequestModifier requestModifier) {
        PathModifier path = requestModifier != null ? requestModifier.getPath() : null;
        PatternSyntaxException invalid = path != null ? path.regexProblem() : null;
        if (invalid == null) {
            return 0;
        }
        add(problems, SchemaProblem.problem(SchemaProblem.Kind.OTHER, "the regex does not compile: " + invalid.getDescription()
                + (invalid.getIndex() >= 0 ? " near index " + invalid.getIndex() : ""))
            .location(location + ".httpOverrideForwardedRequest.requestModifier.path.regex")
            .pointer(pointer + "/httpOverrideForwardedRequest/requestModifier/path/regex")
            .hint("write a Java regular expression, and escape a literal (, [, {, *, +, ?, | or \\ with a backslash")
            .build());
        return 1;
    }

    private static void add(List<SchemaProblem> problems, SchemaProblem problem) {
        if (problems.size() < MAX_REPORTED) {
            problems.add(problem);
        }
    }
}
