package org.mockserver.mock;

import org.mockserver.error.ErrorForm;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.error.RequestErrors;
import org.mockserver.file.FileReader;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.RegexStringMatcher;
import org.mockserver.model.*;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.jsonschema.JsonSchemaDefinitionChecker;
import org.mockserver.validator.xmlschema.XmlSchemaValidator;
import org.slf4j.event.Level;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog;

/**
 * Refuses an expectation whose request matcher holds a schema that cannot work: a JSON Schema or XML Schema body, or a
 * JSON Schema for a method, path, header, cookie, query, path or form parameter, that does not compile, or that never
 * matches or is undecided for every request when every request the expectation matches must pass it. A value schema
 * that is not a JSON object is not used, so it matches every value, or none when negated: refused as not compiling when
 * its constructor compiled it and failed, and as matching no value where it must pass when negated. The same never-matching or undecided schema where a
 * request can match without passing it (negated, under an optional key, one of several values a {@code MATCHING_KEY}
 * key selects, in one of several {@code anyOf} branches or a conditional branch, a path schema matched as a template
 * because of path parameters, a path parameter of an expectation with no path, or a value schema with
 * {@code "nullable": true} at its root, which a blank value matches) only logs a WARN, as does any other mistake, such
 * as an unknown keyword; such an expectation is saved and matches as before.
 */
public final class ExpectationSchemaCheck {

    private static final int MAX_REPORTED = 20;
    private static final int MAX_XML_PROBLEM_CHARACTERS = 500;
    private static final String NOT_REQUIRED = " (not refused, because a request can match without passing this schema)";

    private ExpectationSchemaCheck() {
    }

    /**
     * Thrown for an expectation whose request matcher holds a schema that cannot work; a client error, answered
     * {@code 400}.
     */
    public static final class InvalidSchemaException extends MockServerErrorException {
        private static final long serialVersionUID = 1L;

        // its message stays as it was for in-process callers; a response is written from the error
        InvalidSchemaException(String message, MockServerError error) {
            super(message, error, ErrorForm.TEXT);
        }
    }

    /**
     * @throws InvalidSchemaException when a schema in {@code expectation}'s request matcher cannot work
     */
    public static void check(MockServerLogger mockServerLogger, Expectation expectation) {
        check(mockServerLogger, expectation, 1);
    }

    /**
     * Checks every expectation of one request before any is saved, so one that cannot work refuses them all; nothing is
     * logged, as each is checked again when it is added.
     *
     * @throws InvalidSchemaException when a schema in any of {@code expectations}' request matchers cannot work
     */
    public static void checkAll(Expectation... expectations) {
        for (Expectation expectation : expectations) {
            check(null, expectation, expectations.length);
        }
    }

    private static void check(MockServerLogger mockServerLogger, Expectation expectation, int batchSize) {
        if (expectation == null || expectation.getHttpRequest() == null) {
            return;
        }
        Findings findings = new Findings();
        checkRequestDefinition(findings, "httpRequest", expectation.getHttpRequest(), true);
        if (!findings.warnings.isEmpty() && mockServerLogger != null && mockServerLogger.isEnabledForInstance(Level.WARN)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                    .setLogLevel(Level.WARN)
                    .setMessageFormat("expectation:{}has a schema that is saved but may not match the way it reads:{}")
                    .setArguments(id(expectation), list(findings.warnings, findings.omittedWarnings))
            );
        }
        if (!findings.problems.isEmpty()) {
            int count = findings.problems.size() + findings.omittedProblems;
            String summary = "invalid schema in expectation " + id(expectation)
                + (batchSize > 1 ? ", so none of the " + batchSize + " expectations in this request was saved" : ", so it was not saved");
            MockServerError error = MockServerError.error(ErrorKind.INVALID_EXPECTATION, summary)
                .problems(findings.located)
                .problemsNotShown(findings.omittedProblems)
                .fix(findings.compileFailed ? "correct each schema listed; a schema that does not compile is checked for other problems once it compiles" : "correct each schema listed")
                .build();
            throw new InvalidSchemaException(summary + ": " + count + " error" + (count > 1 ? "s" : "") + ":" + list(findings.problems, findings.omittedProblems)
                + (findings.compileFailed ? NEW_LINE + "a schema that does not compile is checked for other problems once it compiles" : ""), error);
        }
    }

    /**
     * A verification's request matcher checked as saving an expectation with it would be: null when it can match a
     * request, otherwise an {@link ErrorKind#INVALID_REQUEST} error headed {@code summary} listing each schema that
     * stops it matching, located under {@code field} in the request body, such as {@code httpRequests[1]}. Without
     * this, a matcher that matches no request would let a {@code never()} or {@code atMost} verification pass.
     */
    public static MockServerError.Builder verificationRefusal(RequestDefinition requestDefinition, String field, String summary) {
        Findings findings = new Findings();
        checkRequestDefinition(findings, field, requestDefinition, true);
        if (findings.problems.isEmpty()) {
            return null;
        }
        List<SchemaProblem> located = new ArrayList<>();
        for (SchemaProblem problem : findings.located) {
            located.add(problem.toBuilder().pointer(RequestErrors.pointer(problem.getLocation())).build());
        }
        return MockServerError.error(ErrorKind.INVALID_REQUEST, summary)
            .problems(located)
            .problemsNotShown(findings.omittedProblems);
    }

    /**
     * The expectation's id as it can be shown in a response or log: control characters escaped, cut to 80 characters.
     */
    static String id(Expectation expectation) {
        return JsonSchemaDefinitionChecker.abbreviate(String.valueOf(expectation.getId()), 80);
    }

    private static String list(List<String> items, int omitted) {
        StringBuilder text = new StringBuilder();
        for (String item : items) {
            text.append(NEW_LINE).append(" - ").append(item);
        }
        if (omitted > 0) {
            text.append(NEW_LINE).append(" - and ").append(omitted).append(" more");
        }
        return text.toString();
    }

    private static final class Findings {
        private final List<String> problems = new ArrayList<>();
        // the same problems, each located at the expectation field whose schema it is in
        private final List<SchemaProblem> located = new ArrayList<>();
        private final List<String> warnings = new ArrayList<>();
        private int omittedProblems;
        private int omittedWarnings;
        private boolean compileFailed;

        // mustPass: every request the expectation matches passes this schema, so one that cannot match is refused
        void add(String field, String kind, JsonSchemaDefinitionChecker.Result result, boolean mustPass) {
            List<String> compileProblems = result.getCompileProblems();
            compileFailed |= !compileProblems.isEmpty();
            for (String problem : mustPass ? result.getProblems() : compileProblems) {
                problem(field, kind + " " + problem);
            }
            if (!mustPass) {
                for (String problem : result.getProblems()) {
                    if (!compileProblems.contains(problem)) {
                        warning(field + " " + kind + " " + problem + (problem.startsWith("$") ? NOT_REQUIRED : ""));
                    }
                }
            }
            for (String warning : result.getWarnings()) {
                warning(field + " " + kind + " " + warning);
            }
            // every compile problem is also a problem, so the rest of those the checker did not list only warn here
            omittedProblems += mustPass ? result.getOmittedProblems() : result.getOmittedCompileProblems();
            omittedWarnings += result.getOmittedWarnings() + (mustPass ? 0 : Math.max(0, result.getOmittedProblems() - result.getOmittedCompileProblems()));
        }

        void compileProblem(String field, String problem) {
            compileFailed = true;
            problem(field, problem);
        }

        // field: where in the expectation, such as httpRequest.body; problem: what is wrong with its schema
        void problem(String field, String problem) {
            if (problems.size() < MAX_REPORTED) {
                problems.add(escapeControlCharactersForLog(field + " " + problem));
                located.add(SchemaProblem.problem(SchemaProblem.Kind.SCHEMA_INVALID, problem).location("$." + field).build());
            } else {
                omittedProblems++;
            }
        }

        void warning(String warning) {
            if (warnings.size() < MAX_REPORTED) {
                warnings.add(escapeControlCharactersForLog(warning));
            } else {
                omittedWarnings++;
            }
        }
    }

    private static void checkRequestDefinition(Findings findings, String field, RequestDefinition requestDefinition, boolean mustPass) {
        if (requestDefinition == null) {
            return;
        }
        boolean required = mustPass && !requestDefinition.isNot();
        if (requestDefinition instanceof HttpRequest) {
            HttpRequest request = (HttpRequest) requestDefinition;
            checkString(findings, field + ".method", request.getMethod(), required);
            boolean hasPathParameters = request.getPathParameters() != null && !request.getPathParameters().isEmpty();
            // with path parameters, a path that holds '{' is matched as a template, so a path schema is not used
            boolean pathTemplate = hasPathParameters && request.getPath() != null && request.getPath().getValue() != null && request.getPath().getValue().contains("{");
            checkString(findings, field + ".path", request.getPath(), required && !pathTemplate);
            checkString(findings, field + ".clientIp", request.getClientIp(), required);
            // path parameters are matched only when the expectation has a path
            boolean hasPath = request.getPath() != null && !request.getPath().isBlank();
            if (hasPathParameters && !hasPath && holdsSchema(request.getPathParameters())) {
                findings.warning(field + ".pathParameters are not matched, because path parameters are only matched when the expectation has a path");
            }
            checkMultiValues(findings, field + ".pathParameters", request.getPathParameters(), required && hasPath);
            checkMultiValues(findings, field + ".queryStringParameters", request.getQueryStringParameters(), required);
            checkMultiValues(findings, field + ".headers", request.getHeaders(), required);
            if (request.getCookies() != null) {
                for (KeyAndValue cookie : request.getCookies().getEntries()) {
                    String cookieField = field + ".cookies" + key(cookie.getName());
                    boolean cookieRequired = required && keyRequired(cookie.getName());
                    checkString(findings, cookieField + " name", cookie.getName(), cookieRequired);
                    checkString(findings, cookieField, cookie.getValue(), cookieRequired);
                }
            }
            checkBody(findings, field + ".body", request.getBody(), required);
        } else if (requestDefinition instanceof AnyOfRequestDefinition) {
            List<RequestDefinition> anyOf = ((AnyOfRequestDefinition) requestDefinition).getAnyOf();
            for (int i = 0; i < anyOf.size(); i++) {
                checkRequestDefinition(findings, field + ".anyOf[" + i + "]", anyOf.get(i), required && anyOf.size() == 1);
            }
        } else if (requestDefinition instanceof ConditionalRequestDefinition) {
            ConditionalRequestDefinition conditional = (ConditionalRequestDefinition) requestDefinition;
            checkRequestDefinition(findings, field + ".if", conditional.getIf(), false);
            checkRequestDefinition(findings, field + ".then", conditional.getThen(), false);
            checkRequestDefinition(findings, field + ".else", conditional.getElse(), false);
        }
    }

    private static String lowerCaseName(NottableString name) {
        return name == null || name.getValue() == null ? "" : name.getValue().toLowerCase(Locale.ROOT);
    }

    // a request can match without an entry whose key is negated or optional
    private static boolean keyRequired(NottableString name) {
        return name == null || !(name.isNot() || name.isOptional());
    }

    private static void checkMultiValues(Findings findings, String field, KeysToMultiValues<? extends KeyToMultiValue, ?> multiValues, boolean mustPass) {
        if (multiValues == null) {
            return;
        }
        boolean matchingKey = multiValues.getKeyMatchStyle() == KeyMatchStyle.MATCHING_KEY;
        // a MATCHING_KEY key matches when any one of the values of the entries it selects does (NottableStringMultiMap.getAll):
        // a literal key selects the entries equal to it ignoring case and, as a negated key matches every key it does not
        // name, every entry with a negated key; any other key may select every entry
        Map<String, Integer> entriesWithValuesByName = new HashMap<>();
        int entriesWithValues = 0;
        int negatedEntriesWithValues = 0;
        if (matchingKey) {
            for (KeyToMultiValue entry : multiValues.getEntries()) {
                if (!entry.getValues().isEmpty()) {
                    entriesWithValuesByName.merge(lowerCaseName(entry.getName()), 1, Integer::sum);
                    entriesWithValues++;
                    if (entry.getName() != null && entry.getName().isNot()) {
                        negatedEntriesWithValues++;
                    }
                }
            }
        }
        for (KeyToMultiValue entry : multiValues.getEntries()) {
            String entryField = field + key(entry.getName());
            boolean keyRequired = mustPass && keyRequired(entry.getName());
            checkString(findings, entryField + " name", entry.getName(), keyRequired);
            boolean shared = matchingKey && (entry.getValues().size() > 1
                || (literalKey(entry.getName()) ? entriesWithValuesByName.getOrDefault(lowerCaseName(entry.getName()), 0) + negatedEntriesWithValues : entriesWithValues) > 1);
            for (NottableString value : entry.getValues()) {
                checkString(findings, entryField, value, keyRequired && !shared);
            }
        }
    }

    private static boolean holdsSchema(KeysToMultiValues<? extends KeyToMultiValue, ?> multiValues) {
        for (KeyToMultiValue entry : multiValues.getEntries()) {
            if (entry.getName() instanceof NottableSchemaString || entry.getValues().stream().anyMatch(value -> value instanceof NottableSchemaString)) {
                return true;
            }
        }
        return false;
    }

    private static boolean literalKey(NottableString name) {
        return name != null && !(name instanceof NottableMatcherString) && !name.isNot() && RegexStringMatcher.isLiteralKey(name.getValue());
    }

    private static void checkBody(Findings findings, String field, Body<?> body, boolean mustPass) {
        if (body == null) {
            return;
        }
        boolean required = mustPass && !body.isNot() && !Boolean.TRUE.equals(body.getOptional());
        if (body instanceof JsonSchemaBody) {
            String schema = jsonSchemaText(((JsonSchemaBody) body).getValue());
            if (schema != null) {
                findings.add(field, "JSON schema", JsonSchemaDefinitionChecker.check(schema, false), required);
            }
        } else if (body instanceof XmlSchemaBody) {
            XmlSchemaBody xmlSchemaBody = (XmlSchemaBody) body;
            if (xmlSchemaBody.getValue() != null) {
                // the problems the matcher's own compile would give, one line each
                SchemaProblemReport report = XmlSchemaValidator.compileProblems(xmlSchemaBody.getValue(), xmlSchemaBody.getSourceUri());
                for (SchemaProblem problem : report.getProblems()) {
                    String redacted = withoutQueries(JsonSchemaDefinitionChecker.withoutCredentials(problem.line()));
                    findings.problem(field, "XML schema is invalid: " + JsonSchemaDefinitionChecker.abbreviate(redacted, MAX_XML_PROBLEM_CHARACTERS));
                }
                findings.omittedProblems += (int) Math.min(Integer.MAX_VALUE, report.getErrorCount() - report.getProblems().size());
            }
        } else if (body instanceof ParameterBody && ((ParameterBody) body).getValue() != null) {
            checkMultiValues(findings, field + ".parameters", ((ParameterBody) body).getValue(), required);
        } else if (body instanceof AllOfBody && ((AllOfBody) body).getValue() != null) {
            List<Body> allOf = ((AllOfBody) body).getValue();
            for (int i = 0; i < allOf.size(); i++) {
                checkBody(findings, field + ".allOf[" + i + "]", allOf.get(i), required);
            }
        }
    }

    // the schema a JSON Schema body is matched with, as JsonSchemaValidator reads it; null when it reports the problem itself
    private static String jsonSchemaText(String value) {
        if (value == null) {
            return null;
        }
        if (value.trim().endsWith(".json")) {
            try {
                return FileReader.readFileFromClassPathOrPath(value);
            } catch (RuntimeException unreadable) {
                return null;
            }
        }
        return value.trim().endsWith("}") ? value : null;
    }

    // a query in a reference the XML parser quotes, such as 'x.xsd?token=...', may hold a credential; linear in length
    static String withoutQueries(String text) {
        StringBuilder result = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '?' && i > 0 && !endsReference(text.charAt(i - 1)) && text.charAt(i - 1) != '?') {
                int end = i + 1;
                boolean assignment = false;
                while (end < text.length() && !endsReference(text.charAt(end))) {
                    assignment |= text.charAt(end) == '=';
                    end++;
                }
                if (assignment) {
                    i = end;
                    continue;
                }
                // a later '?' before end would end at the same place, so it holds no '=' either
                result.append(text, i, end);
                i = end;
                continue;
            }
            result.append(c);
            i++;
        }
        return result.toString();
    }

    // '#', a quote, or whitespace as a regex \\s reads it
    private static boolean endsReference(char c) {
        return "#'\" \t\n\u000B\f\r".indexOf(c) >= 0;
    }

    private static void checkString(Findings findings, String field, NottableString value, boolean mustPass) {
        if (value instanceof NottableSchemaString && value.getValue() != null && !value.getValue().isBlank()) {
            NottableSchemaString schema = (NottableSchemaString) value;
            if (!schema.usesSchema()) {
                // matching does not use a schema whose root is not a JSON object: it matches every value, or none when negated
                if (schema.compileFailed()) {
                    findings.compileProblem(field, "schema $: the schema cannot be compiled: " + (value.isNot() ? "a negated schema must be a JSON object" : "it is not a JSON object"));
                } else if (value.isNot()) {
                    String matchesNoValue = "schema $: is negated and not a JSON object, so it matches no value";
                    if (mustPass) {
                        findings.problem(field, matchesNoValue);
                    } else {
                        findings.warning(field + " " + matchesNoValue + NOT_REQUIRED);
                    }
                } else {
                    findings.warning(field + " schema $: is not a JSON object, so it is not used and matches every value");
                }
                return;
            }
            // a blank value matches a schema with "nullable": true at its root without the schema being used
            boolean required = mustPass && !value.isNot() && !schema.matchesBlankValues();
            findings.add(field, "schema", JsonSchemaDefinitionChecker.check(value.getValue(), true), required);
        }
    }

    private static String key(NottableString name) {
        String text = name != null && name.getValue() != null ? name.getValue() : "";
        if (name instanceof NottableSchemaString) {
            text = "(schema)";
        } else {
            text = JsonSchemaDefinitionChecker.abbreviate(text, 80);
        }
        return "[\"" + text.replace("\"", "\\\"") + "\"]";
    }
}
