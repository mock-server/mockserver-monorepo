package org.mockserver.matchers;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.annotations.VisibleForTesting;
import org.apache.commons.lang3.StringUtils;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.GraphQLBody;
import org.mockserver.model.SelectionSetMatchType;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.io.IOException;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static org.apache.commons.lang3.StringUtils.isNotBlank;

public class GraphQLMatcher extends BodyMatcher<String> {
    private static final String[] EXCLUDED_FIELDS = {"mockServerLogger", "objectMapper", "paramsValidator", "compiledOperationNamePattern", "astMatcher", "impliedOperationName"};
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private final MockServerLogger mockServerLogger;
    private final String query;
    private final String operationName;
    private final String variablesSchema;
    private final SelectionSetMatchType selectionSetMatchType;
    private JsonSchemaValidator paramsValidator;
    private Pattern compiledOperationNamePattern;
    // the name of the only operation in the query: the operation a request that names none runs, so its name
    private String impliedOperationName;
    private GraphQLAstMatcher astMatcher;

    private static final Pattern LITERAL_OPERATION_NAME_PATTERN = Pattern.compile("[a-zA-Z0-9_/.-]+");

    public GraphQLMatcher(MockServerLogger mockServerLogger, GraphQLBody graphQLBody) {
        this(mockServerLogger, graphQLBody.getQuery(), graphQLBody.getOperationName(), graphQLBody.getVariablesSchema(),
            graphQLBody.getSelectionSetMatchType(), graphQLBody);
    }

    public GraphQLMatcher(MockServerLogger mockServerLogger, String query, String operationName, String variablesSchema) {
        this(mockServerLogger, query, operationName, variablesSchema, null, null);
    }

    private GraphQLMatcher(MockServerLogger mockServerLogger, String query, String operationName, String variablesSchema,
                           SelectionSetMatchType selectionSetMatchType, GraphQLBody graphQLBody) {
        this.mockServerLogger = mockServerLogger;
        this.selectionSetMatchType = selectionSetMatchType;
        this.query = query != null ? normalizeQuery(query) : null;
        this.operationName = operationName;
        this.variablesSchema = variablesSchema;
        if (isNotBlank(operationName)) {
            if (LITERAL_OPERATION_NAME_PATTERN.matcher(operationName).matches()) {
                compiledOperationNamePattern = null;
            } else {
                try {
                    compiledOperationNamePattern = Pattern.compile(operationName);
                } catch (PatternSyntaxException e) {
                    compiledOperationNamePattern = null;
                }
            }
        }
        if (isNotBlank(operationName) && query != null && (selectionSetMatchType == null || selectionSetMatchType == SelectionSetMatchType.NORMALISED_STRING)) {
            impliedOperationName = onlyOperationName(query);
        }
        if (isNotBlank(variablesSchema)) {
            paramsValidator = new JsonSchemaValidator(mockServerLogger, variablesSchema);
        }
        if (selectionSetMatchType != null && selectionSetMatchType != SelectionSetMatchType.NORMALISED_STRING && graphQLBody != null) {
            astMatcher = new GraphQLAstMatcher(graphQLBody);
        }
    }

    /**
     * Replace the AST matcher, so a test can make the AST match fail.
     */
    @VisibleForTesting
    GraphQLMatcher withAstMatcher(GraphQLAstMatcher astMatcher) {
        this.astMatcher = astMatcher;
        return this;
    }

    public boolean matches(final MatchDifference context, final String matched) {
        boolean result = false;
        boolean alreadyLoggedMatchFailure = false;
        // the mark is only read when a negation could turn an undecided match into a match
        long undecidedMark = not ? MatchIndeterminacy.mark() : 0L;

        if (StringUtils.isBlank(query)) {
            if (context != null) {
                context.addDifference(mockServerLogger, "graphql match failed expected query:{}found:{}failed because:{}", "null", matched, "query was null");
                alreadyLoggedMatchFailure = true;
            }
        } else if (StringUtils.isBlank(matched)) {
            if (context != null) {
                context.addDifference(mockServerLogger, "graphql match failed expected query:{}found:{}failed because:{}", query, "null", "request body was empty");
                alreadyLoggedMatchFailure = true;
            }
        } else if (astMatcher != null) {
            // AST-based matching (AST_EXACT or AST_SUBSET)
            try {
                result = astMatcher.matches(matched);
                if (!result && context != null) {
                    context.addDifference(mockServerLogger, "graphql AST match failed expected query:{}found:{}mode:{}", query, matched, selectionSetMatchType.name());
                    alreadyLoggedMatchFailure = true;
                }
                if (result && paramsValidator != null) {
                    result = variablesMatchInAstMode(matched, context);
                }
            } catch (Throwable throwable) {
                // the AST matcher reads any text, so a failure decides nothing
                return CaughtMatchFailure.undecided(mockServerLogger, context, throwable, "graphql AST", query, matched);
            }
        } else {
            try {
                JsonNode rootNode = OBJECT_MAPPER.readTree(matched);

                result = matchesSingleRequest(rootNode, context);
                if (!result && !alreadyLoggedMatchFailure && context != null) {
                    context.addDifference(mockServerLogger, "graphql match failed expected query:{}found:{}failed because:{}", query, matched, "query did not match or invalid GraphQL format");
                    alreadyLoggedMatchFailure = true;
                }
            } catch (Throwable throwable) {
                if (context != null) {
                    context.addDifference(mockServerLogger, throwable, "graphql match failed expected query:{}found:{}failed because:{}", query, matched, throwable.getMessage());
                    alreadyLoggedMatchFailure = true;
                }
            }
        }

        if (!result && !alreadyLoggedMatchFailure && context != null) {
            context.addDifference(mockServerLogger, "graphql match failed expected query:{}found:{}", query, matched);
        }

        if (not && MatchIndeterminacy.since(undecidedMark)) {
            return false;
        }
        return not != result;
    }

    private boolean matchesSingleRequest(JsonNode node, MatchDifference context) {
        JsonNode queryNode = node.get("query");
        if (queryNode == null) {
            return false;
        }

        String actualQuery = normalizeQuery(queryNode.asText());
        if (!query.equals(actualQuery)) {
            return false;
        }

        if (isNotBlank(operationName)) {
            JsonNode operationNameNode = node.get("operationName");
            // GraphQL over HTTP: in a JSON body only a null operationName is the same as none; an empty one is a name
            // (only a GET's empty query parameter means none, and the body is what is matched here)
            String actualOperationName = operationNameNode == null || operationNameNode.isNull()
                ? impliedOperationName : operationNameNode.asText();
            if (actualOperationName == null || !operationNameMatches(actualOperationName)) {
                return false;
            }
        }

        return paramsValidator == null || variablesMatch(node, context);
    }

    /**
     * The AST modes read a raw GraphQL body as well as a JSON one, but only a JSON body carries variables.
     */
    private boolean variablesMatchInAstMode(String matched, MatchDifference context) {
        JsonNode rootNode;
        try {
            rootNode = OBJECT_MAPPER.readTree(matched);
        } catch (IOException notJson) {
            rootNode = null;
        }
        if (rootNode == null || !rootNode.isObject()) {
            if (context != null) {
                context.addDifference(mockServerLogger, "graphql variables schema match failed expected:{}found:{}failed because:{}", variablesSchema, matched, "the body is not a JSON object, so it has no variables");
            }
            return false;
        }
        return variablesMatch(rootNode, context);
    }

    private boolean variablesMatch(JsonNode node, MatchDifference context) {
        JsonNode variablesNode = node.get("variables");
        if (variablesNode == null) {
            return false;
        }
        SchemaProblemReport validation;
        try {
            validation = paramsValidator.report(variablesNode.toString(), MatchDifference.foundValues(mockServerLogger, context));
        } catch (Throwable throwable) {
            // a validation that fails decides nothing, so it is a non-match even when negated
            MatchIndeterminacy.record();
            if (context != null) {
                context.addSchemaUndecided(mockServerLogger, throwable, "graphql variables schema validation undecided because:{}schema:{}", SchemaProblems.undecided(throwable), SchemaProblems.abbreviateSchema(variablesSchema));
            }
            return false;
        }
        if (!validation.isValid()) {
            if (context != null) {
                context.addSchemaFailure(mockServerLogger, "graphql variables schema validation failed because:{}schema:{}", validation, SchemaProblems.abbreviateSchema(variablesSchema));
            }
            return false;
        }

        return true;
    }

    private boolean operationNameMatches(String actualOperationName) {
        if (operationName.equals(actualOperationName)) {
            return true;
        }
        if (compiledOperationNamePattern != null) {
            // operationName is a user-supplied regex from the expectation; bound its evaluation with the
            // shared regex matching timeout so a pathological pattern cannot pin a worker thread (ReDoS)
            final Pattern pattern = compiledOperationNamePattern;
            return MatchingTimeoutExecutor.matchesWithRegexTimeout(mockServerLogger, "graphql operationName", pattern,
                actualOperationName, true);
        }
        return false;
    }

    private static String onlyOperationName(String query) {
        try {
            String only = null;
            int operations = 0;
            for (graphql.language.Definition<?> definition : graphql.parser.Parser.parse(query).getDefinitions()) {
                if (definition instanceof graphql.language.OperationDefinition) {
                    operations++;
                    only = ((graphql.language.OperationDefinition) definition).getName();
                }
            }
            return operations == 1 ? only : null;
        } catch (RuntimeException notAQuery) {
            return null;
        }
    }

    static String normalizeQuery(String query) {
        StringBuilder result = new StringBuilder(query.length());
        boolean inString = false;
        boolean inBlockString = false;
        boolean lastWasWhitespace = false;
        char[] chars = query.toCharArray();
        int len = chars.length;

        for (int i = 0; i < len; i++) {
            char c = chars[i];

            if (inBlockString) {
                if (c == '"' && i + 2 < len && chars[i + 1] == '"' && chars[i + 2] == '"') {
                    result.append("\"\"\"");
                    i += 2;
                    inBlockString = false;
                } else {
                    result.append(c);
                }
                continue;
            }

            if (inString) {
                result.append(c);
                if (c == '\\' && i + 1 < len) {
                    result.append(chars[++i]);
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }

            if (c == '"') {
                if (i + 2 < len && chars[i + 1] == '"' && chars[i + 2] == '"') {
                    lastWasWhitespace = false;
                    result.append("\"\"\"");
                    i += 2;
                    inBlockString = true;
                } else {
                    lastWasWhitespace = false;
                    result.append(c);
                    inString = true;
                }
                continue;
            }

            if (c == '#') {
                while (i < len && chars[i] != '\n') {
                    i++;
                }
                lastWasWhitespace = true;
                continue;
            }

            if (Character.isWhitespace(c) || c == ',') {
                lastWasWhitespace = true;
                continue;
            }

            boolean isPunctuation = c == '{' || c == '}' || c == '(' || c == ')' || c == ':' || c == '!' || c == '@' || c == '[' || c == ']' || c == '=' || c == '|' || c == '&' || c == '.';
            if (lastWasWhitespace && result.length() > 0 && !isPunctuation) {
                char prev = result.charAt(result.length() - 1);
                boolean prevIsPunctuation = prev == '{' || prev == '}' || prev == '(' || prev == ')' || prev == ':' || prev == '!' || prev == '@' || prev == '[' || prev == ']' || prev == '=' || prev == '|' || prev == '&' || prev == '.';
                if (!prevIsPunctuation) {
                    result.append(' ');
                }
            }
            lastWasWhitespace = false;
            result.append(c);
        }
        return result.toString();
    }

    public boolean isBlank() {
        return StringUtils.isBlank(query);
    }

    @Override
    @JsonIgnore
    protected String[] fieldsExcludedFromEqualsAndHashCode() {
        return EXCLUDED_FIELDS;
    }
}
