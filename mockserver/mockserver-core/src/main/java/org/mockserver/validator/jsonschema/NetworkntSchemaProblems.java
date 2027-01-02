package org.mockserver.validator.jsonschema;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.path.NodePath;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblem.Kind;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

import static org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog;
import static org.mockserver.validator.SchemaProblems.MAX_ENUM_VALUES;
import static org.mockserver.validator.SchemaProblems.MAX_LOCATION_CHARACTERS;
import static org.mockserver.validator.SchemaProblems.MAX_MESSAGE_CHARACTERS;
import static org.mockserver.validator.SchemaProblems.MAX_VALUE_CHARACTERS;
import static org.mockserver.validator.SchemaProblems.shorten;

/**
 * Builds {@link SchemaProblem}s from networknt json-schema-validator errors, from each error's keyword, instance
 * location, evaluation path, schema node and instance node, never from its message text. A keyword without its
 * own wording keeps the library's message.
 */
final class NetworkntSchemaProblems {

    private static final Set<String> JSON_TYPES = Set.of("string", "number", "integer", "boolean", "object", "array", "null", "any");
    private static final Map<String, String> FORMATS = new HashMap<>();

    static {
        FORMATS.put("email", "email address");
        FORMATS.put("idn-email", "email address");
        FORMATS.put("ipv4", "IPv4 address");
        FORMATS.put("ipv6", "IPv6 address");
        FORMATS.put("hostname", "host name");
        FORMATS.put("idn-hostname", "host name");
        FORMATS.put("uri", "URI");
        FORMATS.put("uri-reference", "URI reference");
        FORMATS.put("iri", "IRI");
        FORMATS.put("iri-reference", "IRI reference");
        FORMATS.put("uuid", "UUID");
        FORMATS.put("date-time", "date-time (RFC 3339, such as 2024-01-31T12:00:00Z)");
        FORMATS.put("date", "date (RFC 3339, such as 2024-01-31)");
        FORMATS.put("time", "time (RFC 3339, such as 12:00:00Z)");
        FORMATS.put("duration", "duration (ISO 8601, such as P3D)");
        FORMATS.put("regex", "regular expression");
        FORMATS.put("json-pointer", "JSON pointer");
        FORMATS.put("relative-json-pointer", "relative JSON pointer");
        FORMATS.put("uri-template", "URI template");
    }

    private NetworkntSchemaProblems() {
    }

    /**
     * The report for {@code errors}. Problems are built until their text reaches {@code maxCharacters}; the errors
     * after that, and those the execution context did not keep, are only counted.
     *
     * @param mockServerSchema the type MockServer's own schema describes, or null for a user's schema
     */
    static SchemaProblemReport report(List<Error> errors, UnaryOperator<String> redactor, long maxCharacters, Class<?> mockServerSchema) {
        return report(errors, redactor, maxCharacters, mockServerSchema, null);
    }

    /**
     * @param root the schema validated against, which gives how many alternatives an {@code anyOf} has, or null
     */
    static SchemaProblemReport report(List<Error> errors, UnaryOperator<String> redactor, long maxCharacters, Class<?> mockServerSchema, Schema root) {
        if (errors.isEmpty()) {
            return SchemaProblemReport.valid();
        }
        return report(errors, redactor, maxCharacters, mockServerSchema, root, problems -> problems);
    }

    /**
     * Changes MockServer's own schemas make to every problem built, before the report orders and limits them.
     */
    interface Refinement {

        /**
         * The problems as reported; if this leaves none, the problems built are reported unchanged.
         */
        List<SchemaProblem> refine(List<SchemaProblem> problems);

        /**
         * {@code problem}, built from {@code error}, saying which alternative it belongs to when the report must say.
         */
        default SchemaProblem labelled(Error error, SchemaProblem problem) {
            return problem;
        }
    }

    /**
     * As {@link #report(List, UnaryOperator, long, Class, Schema)}, with {@code refinement} applied to every problem
     * built, so that the counts and the problems shown are those it gives.
     */
    static SchemaProblemReport report(List<Error> errors, UnaryOperator<String> redactor, long maxCharacters, Class<?> mockServerSchema, Schema root, Refinement refinement) {
        // first, how many alternatives each failed oneOf and anyOf has, so every problem can say which one it is in
        Combinator[] combinators = new Combinator[errors.size()];
        Map<String, Integer> oneOfAlternatives = new HashMap<>();
        Map<String, Integer> anyOfAlternatives = new HashMap<>();
        for (int i = 0; i < errors.size(); i++) {
            Error error = errors.get(i);
            if (error == CappedErrorsExecutionContext.NOT_KEPT) {
                continue;
            }
            if ("oneOf".equals(error.getKeyword()) && error.getSchemaNode() != null && error.getEvaluationPath() != null) {
                oneOfAlternatives.put(error.getEvaluationPath() + "|" + error.getInstanceLocation(), error.getSchemaNode().size());
            }
            combinators[i] = combinator(error);
            if (combinators[i] != null && combinators[i].anyOf && !anyOfAlternatives.containsKey(combinators[i].key)) {
                Integer alternatives = alternatives(root, error);
                if (alternatives != null) {
                    anyOfAlternatives.put(combinators[i].key, alternatives);
                }
            }
        }
        Map<String, SchemaProblem> anyOfSummaries = new LinkedHashMap<>();
        List<SchemaProblem> problems = new ArrayList<>();
        Set<String> lines = new HashSet<>();
        // only MockServer's own schemas label problems, so a user's schema never needs this set
        Set<String> unlabelledLines = null;
        long characters = 0;
        long notKept = 0;
        // past the limit, the distinct problems are built only to count those left out; null until then
        List<SchemaProblem> leftOut = null;
        Map<String, SchemaProblem> leftOutSummaries = null;
        for (int i = 0; i < errors.size(); i++) {
            Error error = errors.get(i);
            if (error == CappedErrorsExecutionContext.NOT_KEPT) {
                notKept++;
                continue;
            }
            boolean overLimit = characters >= maxCharacters;
            if (overLimit && leftOut == null) {
                leftOut = new ArrayList<>();
                leftOutSummaries = new LinkedHashMap<>();
            }
            SchemaProblem.Builder built = describe(error, redactor);
            Combinator combinator = combinators[i];
            if (combinator != null) {
                // a failed anyOf has no error of its own, so its count comes from the schema; null when it cannot be read
                Integer count = combinator.anyOf ? anyOfAlternatives.get(combinator.key) : oneOfAlternatives.get(combinator.key);
                if (count != null && count <= combinator.index) {
                    count = null;
                }
                if (count == null || count > 1) {
                    // inside another oneOf or anyOf, the label names which kind of alternative it counts
                    built.branch((combinator.nested ? (combinator.anyOf ? "anyOf " : "oneOf ") : "") + "alternative " + (combinator.index + 1) + (count == null ? "" : " of " + count), combinator.index);
                }
                if (combinator.anyOf && (count == null || count > 1) && !anyOfSummaries.containsKey(combinator.key) && (!overLimit || !leftOutSummaries.containsKey(combinator.key))) {
                    (overLimit ? leftOutSummaries : anyOfSummaries).put(combinator.key, SchemaProblem.problem(Kind.ANY_OF, "must match at least one of " + (count == null ? "its" : String.valueOf(count)) + " alternatives, matched none")
                        .keyword("anyOf")
                        .location(location(combinator.instance))
                        .pointer(pointer(combinator.instance))
                        .build());
                }
            }
            SchemaProblem problem = built.build();
            SchemaProblem labelled = problem;
            if (mockServerSchema != null) {
                problem = ExpectationSchemaHints.apply(problem);
                labelled = refinement.labelled(error, problem);
            }
            if (overLimit) {
                if (lines.add(labelled.line())) {
                    leftOut.add(labelled);
                }
                continue;
            }
            if (lines.add(labelled.line())) {
                // a problem found in several alternatives is one line once refined, so its text counts once
                if (labelled != problem && unlabelledLines == null) {
                    unlabelledLines = new HashSet<>();
                }
                if (labelled == problem || unlabelledLines.add(problem.line())) {
                    characters += problem.line().length();
                }
                problems.add(labelled);
            }
        }
        List<SchemaProblem> formatted = leftOut == null ? null : new ArrayList<>(problems);
        problems = withSummaries(problems, anyOfSummaries, mockServerSchema);
        List<SchemaProblem> refined = refinement.refine(problems);
        List<SchemaProblem> shown = refined.isEmpty() ? problems : refined;
        long notFormatted = notKept;
        if (leftOut != null) {
            // the problems left out are those the whole list has once merged and refined, less those shown; an error
            // not kept has no content to merge, so it counts as one
            List<SchemaProblem> all = new ArrayList<>(formatted);
            all.addAll(leftOut);
            Map<String, SchemaProblem> allSummaries = new LinkedHashMap<>(anyOfSummaries);
            allSummaries.putAll(leftOutSummaries);
            all = withSummaries(all, allSummaries, mockServerSchema);
            List<SchemaProblem> allRefined = refinement.refine(all);
            notFormatted += Math.max(0, distinctLines(allRefined.isEmpty() ? all : allRefined) - distinctLines(shown));
        }
        return SchemaProblemReport.of(shown, notFormatted, maxCharacters);
    }

    private static List<SchemaProblem> withSummaries(List<SchemaProblem> problems, Map<String, SchemaProblem> anyOfSummaries, Class<?> mockServerSchema) {
        if (mockServerSchema == null) {
            problems.addAll(anyOfSummaries.values());
            return problems;
        }
        return ExpectationSchemaHints.withoutObjectWhereStringAlsoFails(problems);
    }

    private static int distinctLines(List<SchemaProblem> problems) {
        Set<String> lines = new HashSet<>();
        for (SchemaProblem problem : problems) {
            lines.add(problem.line());
        }
        return lines.size();
    }

    private static SchemaProblem.Builder describe(Error error, UnaryOperator<String> redactor) {
        String keyword = error.getKeyword() == null ? "" : error.getKeyword();
        NodePath at = error.getInstanceLocation();
        JsonNode instance = error.getInstanceNode();
        JsonNode schema = error.getSchemaNode();
        switch (keyword) {
            case "type":
                return type(error, at, instance, schema, redactor);
            case "required":
                if (error.getProperty() != null) {
                    NodePath field = at.append(shorten(error.getProperty(), MAX_VALUE_CHARACTERS));
                    return at(SchemaProblem.problem(Kind.REQUIRED, "required field is missing"), keyword, field);
                }
                break;
            case "additionalProperties":
            case "unevaluatedProperties":
                if (error.getProperty() != null) {
                    NodePath field = at.append(shorten(error.getProperty(), MAX_VALUE_CHARACTERS));
                    return at(SchemaProblem.problem(Kind.NOT_ALLOWED, "unevaluatedProperties".equals(keyword) ? "field is not allowed, the schema does not allow unevaluated properties" : "field is not allowed, the schema does not allow additional properties"), keyword, field);
                }
                break;
            case "false":
                return at(SchemaProblem.problem(Kind.NOT_ALLOWED, "is not allowed, its schema is false"), keyword, at);
            case "enum":
                if (schema != null && schema.isArray()) {
                    StringBuilder allowed = new StringBuilder();
                    int shown = 0;
                    for (JsonNode value : schema) {
                        if (shown == MAX_ENUM_VALUES) {
                            break;
                        }
                        allowed.append(shown++ == 0 ? "" : ", ").append(escapeControlCharactersForLog(shorten(value.toString(), MAX_VALUE_CHARACTERS)));
                    }
                    if (schema.size() > MAX_ENUM_VALUES) {
                        allowed.append(" and ").append(schema.size() - MAX_ENUM_VALUES).append(" more");
                    }
                    return found(at(SchemaProblem.problem(Kind.ENUM, "expected one of " + allowed), keyword, at).expected(allowed.toString()), instance, redactor);
                }
                break;
            case "const":
                if (schema != null) {
                    String constant = escapeControlCharactersForLog(shorten(schema.toString(), MAX_VALUE_CHARACTERS));
                    return found(at(SchemaProblem.problem(Kind.CONST, "expected " + constant), keyword, at).expected(constant), instance, redactor);
                }
                break;
            case "pattern":
                if (schema != null) {
                    String pattern = escapeControlCharactersForLog(shorten(text(schema), MAX_VALUE_CHARACTERS));
                    return found(at(SchemaProblem.problem(Kind.PATTERN, "does not match the pattern " + pattern), keyword, at).expected(pattern), instance, redactor);
                }
                break;
            case "format":
                if (schema != null) {
                    String format = text(schema);
                    String described = FORMATS.getOrDefault(format, quoteName(format) + " value");
                    return found(at(SchemaProblem.problem(Kind.FORMAT, "is not a valid " + described), keyword, at).expected(format), instance, redactor);
                }
                break;
            case "minLength":
            case "maxLength":
                if (schema != null && instance != null && instance.isString()) {
                    String value = instance.stringValue();
                    String limit = schema.toString();
                    // the length of a hidden value is hidden too
                    String found = redactor.apply(value) == null ? "" : ", found " + value.codePointCount(0, value.length());
                    return at(SchemaProblem.problem(Kind.LENGTH, ("minLength".equals(keyword) ? "must be at least " : "must be at most ") + limit + " characters" + found), keyword, at)
                        .expected(limit);
                }
                break;
            case "minimum":
            case "maximum":
            case "exclusiveMinimum":
            case "exclusiveMaximum":
            case "multipleOf":
                if (schema != null && schema.isNumber() && instance != null && instance.isNumber()) {
                    return found(at(SchemaProblem.problem(Kind.RANGE, range(keyword, schema.toString(), instance.toString())), keyword, at).expected(schema.toString()), instance, redactor);
                }
                break;
            case "minItems":
            case "maxItems":
                if (schema != null && schema.isIntegralNumber() && instance != null && instance.isArray()) {
                    long limit = schema.longValue();
                    return at(SchemaProblem.problem(Kind.ITEMS, ("minItems".equals(keyword) ? "must have at least " : "must have at most ") + limit + (limit == 1 ? " item" : " items") + ", found " + instance.size()), keyword, at)
                        .expected(String.valueOf(limit));
                }
                return at(SchemaProblem.problem(Kind.ITEMS, libraryMessage(error)), keyword, at);
            case "uniqueItems":
            case "contains":
            case "minContains":
            case "maxContains":
            case "additionalItems":
            case "unevaluatedItems":
                return at(SchemaProblem.problem(Kind.ITEMS, libraryMessage(error)), keyword, at);
            case "oneOf":
                if (schema != null && schema.isArray()) {
                    Object[] arguments = error.getArguments();
                    String matched = arguments != null && arguments.length > 0 && !"0".equals(String.valueOf(arguments[0])) ? String.valueOf(arguments[0]) : "none";
                    return at(SchemaProblem.problem(Kind.ONE_OF, "must match exactly one of " + schema.size() + " alternatives, matched " + matched), keyword, at);
                }
                break;
            case "not":
                if (schema != null) {
                    return at(SchemaProblem.problem(Kind.NOT, "must not match the schema " + escapeControlCharactersForLog(shorten(schema.toString(), MAX_VALUE_CHARACTERS))), keyword, at);
                }
                break;
            default:
                break;
        }
        return at(SchemaProblem.problem(Kind.OTHER, libraryMessage(error)), keyword, at);
    }

    private static SchemaProblem.Builder type(Error error, NodePath at, JsonNode instance, JsonNode schema, UnaryOperator<String> redactor) {
        List<String> types = new ArrayList<>();
        if (schema != null && schema.isString()) {
            types.add(schema.stringValue());
        } else if (schema != null && schema.isArray()) {
            for (JsonNode type : schema) {
                types.add(type.isString() ? type.stringValue() : type.toString());
            }
        }
        if (types.isEmpty()) {
            return at(SchemaProblem.problem(Kind.TYPE, libraryMessage(error)), "type", at);
        }
        for (String type : types) {
            if (!JSON_TYPES.contains(type)) {
                return at(SchemaProblem.problem(Kind.SCHEMA_INVALID, "cannot be checked, because the schema's type " + quoteName(type)
                    + " is not a JSON Schema type (string, number, integer, boolean, object, array or null)"), "type", at);
            }
        }
        StringBuilder expected = new StringBuilder();
        for (int i = 0; i < types.size(); i++) {
            expected.append(i == 0 ? "" : i == types.size() - 1 ? " or " : ", ").append(withArticle(types.get(i)));
        }
        return found(at(SchemaProblem.problem(Kind.TYPE, "expected " + expected), "type", at).expected(String.join(", ", types)), instance, redactor);
    }

    private static String range(String keyword, String bound, String value) {
        switch (keyword) {
            case "multipleOf":
                return "must be a multiple of " + bound;
            case "exclusiveMinimum":
                return "must be greater than " + bound;
            case "exclusiveMaximum":
                return "must be less than " + bound;
            default:
                // a draft-4 exclusive bound fails a value equal to it
                boolean equal = compare(value, bound) == 0;
                if ("minimum".equals(keyword)) {
                    return equal ? "must be greater than " + bound : "must be at least " + bound;
                }
                return equal ? "must be less than " + bound : "must be at most " + bound;
        }
    }

    private static int compare(String value, String bound) {
        try {
            return new BigDecimal(value).compareTo(new BigDecimal(bound));
        } catch (NumberFormatException | ArithmeticException notComparable) {
            return 1;
        }
    }

    private static SchemaProblem.Builder at(SchemaProblem.Builder problem, String keyword, NodePath at) {
        return problem.keyword(keyword).location(location(at)).pointer(pointer(at));
    }

    private static SchemaProblem.Builder found(SchemaProblem.Builder problem, JsonNode instance, UnaryOperator<String> redactor) {
        if (instance == null) {
            return problem;
        }
        String found = show(instance, redactor);
        return problem.found(found).message(problem.build().getMessage() + ", found " + found);
    }

    private static String show(JsonNode instance, UnaryOperator<String> redactor) {
        if (instance.isString()) {
            return SchemaProblems.showString(instance.stringValue(), redactor);
        }
        if (instance.isObject()) {
            return "an object";
        }
        if (instance.isArray()) {
            return "an array of " + instance.size() + (instance.size() == 1 ? " item" : " items");
        }
        return SchemaProblems.showScalar(instance.toString(), redactor);
    }

    private static String libraryMessage(Error error) {
        String message = error.getMessage();
        return message == null ? "is not valid" : escapeControlCharactersForLog(shorten(message, MAX_MESSAGE_CHARACTERS));
    }

    private static String text(JsonNode node) {
        return node.isString() ? node.stringValue() : node.toString();
    }

    private static String quoteName(String name) {
        return SchemaProblems.quote(shorten(name, MAX_VALUE_CHARACTERS));
    }

    static String withArticle(String type) {
        switch (type) {
            case "null":
                return "null";
            case "any":
                return "any value";
            case "integer":
            case "object":
            case "array":
                return "an " + type;
            default:
                return "a " + type;
        }
    }

    static String location(NodePath path) {
        return path == null ? null : shorten(path.toString(), MAX_LOCATION_CHARACTERS);
    }

    static String pointer(NodePath path) {
        if (path == null) {
            return null;
        }
        StringBuilder pointer = new StringBuilder();
        for (int i = 0; i < path.getNameCount(); i++) {
            pointer.append('/').append(String.valueOf(path.getElement(i)).replace("~", "~0").replace("/", "~1"));
            if (pointer.length() > MAX_LOCATION_CHARACTERS) {
                return shorten(pointer.toString(), MAX_LOCATION_CHARACTERS);
            }
        }
        return pointer.toString();
    }

    /**
     * How many alternatives the innermost {@code anyOf} of {@code error} has, read from {@code root} along the
     * error's schema location; null when that location is in another document or does not lead to the same
     * {@code anyOf} as the evaluation path, such as through a {@code $ref}.
     */
    private static Integer alternatives(Schema root, Error error) {
        SchemaLocation location = error.getSchemaLocation();
        NodePath evaluation = error.getEvaluationPath();
        if (root == null || location == null || location.getFragment() == null || evaluation == null || root.getSchemaNode() == null
            || (root.getSchemaLocation() != null && !Objects.equals(root.getSchemaLocation().getAbsoluteIri(), location.getAbsoluteIri()))) {
            return null;
        }
        NodePath fragment = location.getFragment();
        int inFragment = innermostCombinator(fragment);
        int inEvaluation = innermostCombinator(evaluation);
        if (inFragment < 0 || inEvaluation < 0 || fragment.getNameCount() - inFragment != evaluation.getNameCount() - inEvaluation) {
            return null;
        }
        for (int i = 0; i < fragment.getNameCount() - inFragment; i++) {
            if (!Objects.equals(fragment.getElement(inFragment + i), evaluation.getElement(inEvaluation + i))) {
                return null;
            }
        }
        JsonNode node = root.getSchemaNode();
        for (int i = 0; i <= inFragment && node != null; i++) {
            Object element = fragment.getElement(i);
            node = element instanceof Integer ? node.get((Integer) element) : node.get(String.valueOf(element));
        }
        return node != null && node.isArray() ? node.size() : null;
    }

    private static int innermostCombinator(NodePath path) {
        for (int i = path.getNameCount() - 2; i >= 0; i--) {
            Object element = path.getElement(i);
            if (("oneOf".equals(element) || "anyOf".equals(element)) && path.getElement(i + 1) instanceof Integer) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The innermost {@code oneOf} or {@code anyOf} alternative an error was found in, or null.
     */
    private static Combinator combinator(Error error) {
        NodePath evaluation = error.getEvaluationPath();
        if (evaluation == null || error.getInstanceLocation() == null) {
            return null;
        }
        int names = evaluation.getNameCount();
        int at = -1;
        for (int i = names - 2; i >= 0; i--) {
            Object element = evaluation.getElement(i);
            if (("oneOf".equals(element) || "anyOf".equals(element)) && evaluation.getElement(i + 1) instanceof Integer) {
                at = i;
                break;
            }
        }
        if (at < 0) {
            return null;
        }
        NodePath combinatorPath = evaluation;
        for (int i = names - 1; i > at; i--) {
            combinatorPath = combinatorPath.getParent();
        }
        NodePath instance = error.getInstanceLocation();
        for (int steps = instanceSteps(evaluation, at + 2, names - 1); steps > 0 && instance.getParent() != null; steps--) {
            instance = instance.getParent();
        }
        boolean anyOf = "anyOf".equals(evaluation.getElement(at));
        boolean nested = false;
        for (int i = at - 2; i >= 0 && !nested; i--) {
            Object element = evaluation.getElement(i);
            nested = ("oneOf".equals(element) || "anyOf".equals(element)) && evaluation.getElement(i + 1) instanceof Integer;
        }
        return new Combinator(combinatorPath + "|" + instance, instance, (Integer) evaluation.getElement(at + 1), anyOf, nested);
    }

    /**
     * How many levels into the instance the evaluation path elements {@code [from, to)} descend.
     */
    private static int instanceSteps(NodePath evaluation, int from, int to) {
        return instanceLevels(elements(evaluation), from, to)[to - from];
    }

    /**
     * {@code path}'s elements, root first, read in one walk up the path.
     */
    static Object[] elements(NodePath path) {
        Object[] elements = new Object[path.getNameCount()];
        for (int i = elements.length - 1; i >= 0; i--, path = path.getParent()) {
            elements[i] = path.getElement(-1);
        }
        return elements;
    }

    /**
     * For each {@code i} in {@code [from, to]}, how many levels into the instance the evaluation path elements
     * {@code [from, i)} descend, or -1 where element {@code i} is the name or index the element before it takes.
     */
    static int[] instanceLevels(Object[] elements, int from, int to) {
        int[] levels = new int[to - from + 1];
        int steps = 0;
        for (int i = from; i < to; i++) {
            levels[i - from] = steps;
            Object element = elements[i];
            if (!(element instanceof String)) {
                continue;
            }
            boolean named = false;
            switch ((String) element) {
                case "properties":
                case "patternProperties":
                case "prefixItems":
                    steps++;
                    named = true;
                    break;
                case "items":
                    steps++;
                    named = i + 1 < to && elements[i + 1] instanceof Integer;
                    break;
                case "additionalProperties":
                case "additionalItems":
                case "unevaluatedProperties":
                case "unevaluatedItems":
                case "contains":
                    steps++;
                    break;
                case "allOf":
                case "anyOf":
                case "oneOf":
                case "dependencies":
                case "dependentSchemas":
                case "definitions":
                case "$defs":
                    named = true;
                    break;
                default:
                    break;
            }
            if (named && i + 1 < to) {
                i++;
                levels[i - from] = -1;
            }
        }
        levels[to - from] = steps;
        return levels;
    }

    private static final class Combinator {
        private final String key;
        private final NodePath instance;
        private final int index;
        private final boolean anyOf;
        private final boolean nested;

        private Combinator(String key, NodePath instance, int index, boolean anyOf, boolean nested) {
            this.key = key;
            this.instance = instance;
            this.index = index;
            this.anyOf = anyOf;
            this.nested = nested;
        }
    }
}
