package org.mockserver.validator.jsonschema;

import org.apache.commons.lang3.StringUtils;
import org.mockserver.file.FileReader;
import org.mockserver.model.RequestDefinition;
import org.mockserver.openapi.OpenApiSyncPlanner;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblem.Kind;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static org.mockserver.character.Character.NEW_LINE;

/**
 * The MockServer-specific wording for problems found against MockServer's own schemas (expectations, request
 * definitions, verifications), keyed on each problem's kind and location rather than on its text. Problems found
 * against a user's schema never get this wording.
 */
final class ExpectationSchemaHints {

    private static final Set<String> REQUEST_FIELDS_OF_OTHER_ALTERNATIVES = Set.of(
        "secure", "keepAlive", "method", "path", "pathParameters", "queryStringParameters", "body", "headers", "cookies",
        "socketAddress", "localAddress", "remoteAddress", "specUrlOrPayload", "operationId"
    );

    private static final String ACTIONS = "oneOf of the following must be specified [" +
        "httpError, " +
        "httpForward, " +
        "httpForwardClassCallback, " +
        "httpForwardObjectCallback, " +
        "httpForwardTemplate, " +
        "httpForwardValidateAction, " +
        "httpForwardWithFallback, " +
        "httpOverrideForwardedRequest, " +
        "httpResponse, " +
        "httpResponseClassCallback, " +
        "httpResponseObjectCallback, " +
        "httpResponseTemplate" +
        "]";

    private ExpectationSchemaHints() {
    }

    /**
     * {@code problem} reworded for MockServer's schema of {@code type}, or null when it is noise from an alternative
     * the document plainly is not; a problem that implies another adds it to {@code extras}.
     */
    static SchemaProblem apply(SchemaProblem problem, Class<?> type, List<SchemaProblem> extras) {
        String location = problem.getLocation() == null ? "" : problem.getLocation();
        Kind kind = problem.getKind();
        // which alternative of MockServer's own oneOfs a problem is in means nothing to its reader
        problem = problem.toBuilder().branch(null, -1).build();
        if (((location.startsWith("$.httpRequest") && location.endsWith(".body")) || location.endsWith("$.body")) && kind != Kind.NOT_ALLOWED) {
            return reworded(problem, "should match one of its valid types: " + FileReader.readFileFromClassPathOrPath("org/mockserver/model/schema/body.json")
                .replaceAll("#/definitions/draft-07", "http://json-schema.org/draft-07/schema")
                .replaceAll(NEW_LINE, NEW_LINE + "   "));
        }
        if (location.equals("$.specKey") && kind == Kind.PATTERN) {
            return reworded(problem, "invalid specKey, " + OpenApiSyncPlanner.CALLER_SPEC_KEY_RULE);
        }
        if (kind == Kind.REQUIRED && location.endsWith(".specUrlOrPayload")) {
            return reworded(problem, "is missing, but is required, if specifying OpenAPI request matcher");
        }
        if (location.equals("$.httpResponse.body")) {
            return reworded(problem, "should match one of its valid types: " + FileReader.readFileFromClassPathOrPath("org/mockserver/model/schema/bodyWithContentType.json")
                .replaceAll(NEW_LINE, NEW_LINE + "   "));
        }
        if ((location.contains(".httpRequest") || RequestDefinition.class.equals(type)) && kind == Kind.NOT_ALLOWED
            && REQUEST_FIELDS_OF_OTHER_ALTERNATIVES.contains(StringUtils.substringAfterLast(location, "."))) {
            return null;
        }
        if (kind == Kind.TYPE && "array".equals(problem.getExpected()) && "an object".equals(problem.getFound())) {
            if (location.endsWith("cookies")) {
                return reworded(problem, "invalid cookie format, the following are valid examples: " + NEW_LINE + COOKIE_EXAMPLES);
            }
            if (location.endsWith("headers")) {
                return reworded(problem, "invalid header format, the following are valid examples: " + NEW_LINE + examples("Header"));
            }
            if (location.endsWith("pathParameters") || location.endsWith("queryStringParameters")) {
                return reworded(problem, "invalid parameter format, the following are valid examples: " + NEW_LINE + examples("Parameter"));
            }
        }
        // only a top-level field names an action; a field missing inside one, such as $.httpRequest.anyOf, does not
        boolean topLevel = location.indexOf('.', 2) < 0 && location.indexOf('[') < 0;
        if (kind == Kind.REQUIRED && topLevel && location.startsWith("$.http")) {
            extras.add(SchemaProblem.problem(Kind.OTHER, ACTIONS).build());
            return reworded(problem, "is missing, but is required, if specifying action of type " + StringUtils.substringAfter(location, "$.http"));
        }
        if (kind == Kind.REQUIRED && topLevel && location.startsWith("$.grpc")) {
            String fieldName = StringUtils.substringAfter(location, "$.");
            return reworded(problem, "is missing, but is required, if specifying action of type " + fieldName.substring(0, 1).toUpperCase() + fieldName.substring(1));
        }
        return problem;
    }

    /**
     * {@code problems} without each "expected an object" whose location and found value also fail "expected a
     * string": a body or matcher value may be either, so the object alternative adds nothing.
     */
    static List<SchemaProblem> withoutObjectWhereStringAlsoFails(List<SchemaProblem> problems) {
        List<SchemaProblem> kept = new ArrayList<>(problems.size());
        for (SchemaProblem problem : problems) {
            if (!(problem.getKind() == Kind.TYPE && "object".equals(problem.getExpected()) && stringAlsoFails(problem, problems))) {
                kept.add(problem);
            }
        }
        return kept;
    }

    private static boolean stringAlsoFails(SchemaProblem object, List<SchemaProblem> problems) {
        for (SchemaProblem problem : problems) {
            if (problem.getKind() == Kind.TYPE && "string".equals(problem.getExpected())
                && Objects.equals(problem.getLocation(), object.getLocation()) && Objects.equals(problem.getFound(), object.getFound())) {
                return true;
            }
        }
        return false;
    }

    private static SchemaProblem reworded(SchemaProblem problem, String message) {
        return problem.toBuilder().kind(Kind.OTHER).message(message).build();
    }

    private static final String COOKIE_EXAMPLES = "  " + NEW_LINE +
        "     {" + NEW_LINE +
        "         \"exampleRegexCookie\": \"^some +regex$\", " + NEW_LINE +
        "         \"exampleNottedRegexCookie\": \"!notThisValue\", " + NEW_LINE +
        "         \"exampleSimpleStringCookie\": \"simpleStringMatch\"" + NEW_LINE +
        "     }" + NEW_LINE +
        "  " + NEW_LINE +
        "  or:" + NEW_LINE +
        "  " + NEW_LINE +
        "     {" + NEW_LINE +
        "         \"exampleNumberSchemaCookie\": {" + NEW_LINE +
        "             \"type\": \"number\"" + NEW_LINE +
        "         }, " + NEW_LINE +
        "         \"examplePatternSchemaCookie\": {" + NEW_LINE +
        "             \"type\": \"string\", " + NEW_LINE +
        "             \"pattern\": \"^some regex$\"" + NEW_LINE +
        "         }, " + NEW_LINE +
        "         \"exampleFormatSchemaCookie\": {" + NEW_LINE +
        "             \"type\": \"string\", " + NEW_LINE +
        "             \"format\": \"ipv4\"" + NEW_LINE +
        "         }" + NEW_LINE +
        "     }";

    private static String examples(String name) {
        return "  " + NEW_LINE +
            "     {" + NEW_LINE +
            "         \"exampleRegex" + name + "\": [" + NEW_LINE +
            "             \"^some +regex$\"" + NEW_LINE +
            "         ], " + NEW_LINE +
            "         \"exampleNottedAndSimpleString" + name + "\": [" + NEW_LINE +
            "             \"!notThisValue\", " + NEW_LINE +
            "             \"simpleStringMatch\"" + NEW_LINE +
            "         ]" + NEW_LINE +
            "     }" + NEW_LINE +
            "  " + NEW_LINE +
            "  or:" + NEW_LINE +
            "  " + NEW_LINE +
            "     {" + NEW_LINE +
            "         \"exampleSchema" + name + "\": [" + NEW_LINE +
            "             {" + NEW_LINE +
            "                 \"type\": \"number\"" + NEW_LINE +
            "             }" + NEW_LINE +
            "         ], " + NEW_LINE +
            "         \"exampleMultiSchema" + name + "\": [" + NEW_LINE +
            "             {" + NEW_LINE +
            "                 \"type\": \"string\", " + NEW_LINE +
            "                 \"pattern\": \"^some +regex$\"" + NEW_LINE +
            "             }, " + NEW_LINE +
            "             {" + NEW_LINE +
            "                 \"type\": \"string\", " + NEW_LINE +
            "                 \"format\": \"ipv4\"" + NEW_LINE +
            "             }" + NEW_LINE +
            "         ]" + NEW_LINE +
            "     }";
    }
}
