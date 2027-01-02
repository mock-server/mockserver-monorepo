package org.mockserver.validator.jsonschema;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.path.NodePath;
import org.mockserver.file.FileReader;
import org.mockserver.mock.Expectation;
import org.mockserver.openapi.OpenApiSyncPlanner;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblem.Kind;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.validator.SchemaProblems.MAX_VALUE_CHARACTERS;
import static org.mockserver.validator.SchemaProblems.shorten;

/**
 * The MockServer-specific wording for problems found against MockServer's own schemas (expectations, request
 * definitions, verifications), keyed on each problem's kind and location rather than on its text, and the choice of
 * which alternative's problems to report. Problems found against a user's schema never get this wording.
 */
final class ExpectationSchemaHints {

    // keywords that fail at an alternative's own value when that value is not what the alternative allows at all
    private static final Set<String> WRONG_VALUE_KEYWORDS = Set.of("type", "false", "enum", "const");
    private static final Set<String> UNKNOWN_FIELD_KEYWORDS = Set.of("additionalProperties", "unevaluatedProperties");
    private static final int MAX_SUGGESTED_NAME_CHARACTERS = 100;
    private static final int MAX_LABEL_CHARACTERS = 300;
    // the body schemas run to kilobytes, so a problem names their alternatives rather than quoting them
    private static final String BODY_TYPES = bodyTypes("org/mockserver/model/schema/body.json");
    private static final String BODY_WITH_CONTENT_TYPE_TYPES = bodyTypes("org/mockserver/model/schema/bodyWithContentType.json");

    private ExpectationSchemaHints() {
    }

    /**
     * The report for {@code errors} found against MockServer's schema of {@code type}. Where a value fails every
     * alternative of a {@code oneOf} or {@code anyOf}, only the closest alternative's problems are kept; an unknown
     * field names the declared field it is closest to.
     */
    static SchemaProblemReport report(List<Error> errors, UnaryOperator<String> redactor, long maxCharacters, Class<?> type, Schema root) {
        if (errors.isEmpty()) {
            return SchemaProblemReport.valid();
        }
        Closest closest = new Closest(errors, type, root);
        return report(errors, redactor, maxCharacters, type, root, closest.kept(), closest);
    }

    /**
     * The report for the {@code kept} errors, refined; the report for all {@code errors} if that would be valid,
     * because choosing between alternatives never makes a document with errors valid.
     */
    static SchemaProblemReport report(List<Error> errors, UnaryOperator<String> redactor, long maxCharacters, Class<?> type, Schema root,
                                      List<Error> kept, NetworkntSchemaProblems.Refinement refinement) {
        SchemaProblemReport report = NetworkntSchemaProblems.report(kept, redactor, maxCharacters, type, root, refinement);
        return errors.isEmpty() || !report.isValid() ? report : NetworkntSchemaProblems.report(errors, redactor, maxCharacters, type, root);
    }

    /**
     * The alternatives of the body schema at {@code path}: the plain JSON types it takes, then the values of {@code "type"}.
     */
    static String bodyTypes(String path) {
        try {
            com.fasterxml.jackson.databind.JsonNode schema = org.mockserver.serialization.ObjectMapperFactory.createObjectMapper().readTree(FileReader.readFileFromClassPathOrPath(path));
            Set<String> plain = new LinkedHashSet<>();
            List<String> typed = new ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode alternative : schema.path("anyOf")) {
                com.fasterxml.jackson.databind.JsonNode values = alternative.path("properties").path("type").path("enum");
                if (values.isArray() && !values.isEmpty()) {
                    values.forEach(value -> typed.add(value.asText()));
                } else if (alternative.path("type").isTextual()) {
                    plain.add(alternative.path("type").asText());
                }
            }
            List<String> plainTypes = new ArrayList<>(plain);
            String plainText = plainTypes.isEmpty() ? "" : "a JSON " + (plainTypes.size() == 1 ? plainTypes.get(0)
                : String.join(", ", plainTypes.subList(0, plainTypes.size() - 1)) + " or " + plainTypes.get(plainTypes.size() - 1)) + ", or ";
            return plainText + "an object whose \"type\" is one of " + String.join(", ", typed);
        } catch (Exception e) {
            return "see the body types in the REST API specification";
        }
    }

    /**
     * {@code problem} reworded for MockServer's schema; {@link #report} has already
     * removed the alternatives the document is furthest from.
     */
    static SchemaProblem apply(SchemaProblem problem) {
        String location = problem.getLocation() == null ? "" : problem.getLocation();
        Kind kind = problem.getKind();
        // which alternative of MockServer's own oneOfs a problem is in means nothing to its reader
        problem = problem.toBuilder().branch(null, -1).build();
        if (((location.startsWith("$.httpRequest") && location.endsWith(".body")) || location.endsWith("$.body")) && kind != Kind.NOT_ALLOWED) {
            return reworded(problem, "should match one of its valid types: " + BODY_TYPES);
        }
        if (location.equals("$.specKey") && kind == Kind.PATTERN) {
            return reworded(problem, "invalid specKey, " + OpenApiSyncPlanner.CALLER_SPEC_KEY_RULE);
        }
        if (kind == Kind.REQUIRED && location.endsWith(".specUrlOrPayload")) {
            return reworded(problem, "is missing, but is required, if specifying OpenAPI request matcher");
        }
        if (location.equals("$.httpResponse.body")) {
            return reworded(problem, "should match one of its valid types: " + BODY_WITH_CONTENT_TYPE_TYPES);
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
        return problem;
    }

    /**
     * The errors of one validation with those of every alternative but the closest removed, and what to add to or
     * change in the problems built from the errors kept.
     */
    private static final class Closest implements NetworkntSchemaProblems.Refinement {
        private final List<Error> errors;
        private final boolean[] removed;
        // the declared field each unknown field is likely a misspelling of, or null
        private final String[] suggested;
        private final Map<String, String> suggestions = new HashMap<>();
        private final Set<String> suggestedFields = new HashSet<>();
        private final Set<String> typeAlternatives = new HashSet<>();
        private final List<SchemaProblem> added = new ArrayList<>();
        // for each problem added, where the fields it asks for would be, or empty
        private final List<List<String>> addedFields = new ArrayList<>();
        // for the errors of equally close alternatives, the innermost tied alternative each belongs to
        private final Map<Error, Label> alternativeOf = new IdentityHashMap<>();
        private final Map<String, Integer> labelIndexes = new HashMap<>();
        private final Schema root;

        private Closest(List<Error> errors, Class<?> type, Schema root) {
            this.errors = errors;
            this.root = root;
            this.removed = new boolean[errors.size()];
            this.suggested = new String[errors.size()];
            Map<Key, Combinator> combinators = new LinkedHashMap<>();
            Map<Key, Integer> unmatchedOneOfs = new HashMap<>();
            Set<Key> overmatchedOneOfs = new HashSet<>();
            for (int i = 0; i < errors.size(); i++) {
                Error error = errors.get(i);
                NodePath evaluation = error.getEvaluationPath();
                if (error == CappedErrorsExecutionContext.NOT_KEPT || evaluation == null || error.getInstanceLocation() == null) {
                    continue;
                }
                if (error.getProperty() != null && UNKNOWN_FIELD_KEYWORDS.contains(error.getKeyword())) {
                    suggested[i] = closestName(error.getProperty(), declaredFields(root, error), error.getInstanceNode());
                }
                if ("oneOf".equals(error.getKeyword())) {
                    if (matchedNone(error)) {
                        unmatchedOneOfs.put(new Key(evaluation, error.getInstanceLocation()), i);
                    } else {
                        overmatchedOneOfs.add(new Key(evaluation, error.getInstanceLocation()));
                    }
                }
                // each path is read once into arrays, so each oneOf/anyOf step costs the same however deep it is
                Object[] elements = NetworkntSchemaProblems.elements(evaluation);
                int names = elements.length;
                if (names < 3) {
                    continue;
                }
                int[] levels = NetworkntSchemaProblems.instanceLevels(elements, 0, names - 1);
                NodePath[] prefixes = prefixes(evaluation, names);
                List<NodePath> instanceAncestors = ancestors(error.getInstanceLocation());
                int onlyRefsFrom = names - 1;
                while (onlyRefsFrom > 0 && "$ref".equals(elements[onlyRefsFrom - 1])) {
                    onlyRefsFrom--;
                }
                for (int at = 0; at + 2 < names; at++) {
                    Object element = elements[at];
                    if (levels[at] >= 0 && ("oneOf".equals(element) || "anyOf".equals(element)) && elements[at + 1] instanceof Integer) {
                        int steps = levels[names - 1] - levels[at + 2];
                        NodePath instance = instanceAncestors.get(Math.min(steps, instanceAncestors.size() - 1));
                        int depth = at;
                        combinators.computeIfAbsent(new Key(prefixes[at + 1], instance), key -> new Combinator(key, depth, "anyOf".equals(element)))
                            .add((Integer) elements[at + 1], new Member(i, at + 2 >= onlyRefsFrom));
                    }
                }
            }
            List<Combinator> outermostFirst = new ArrayList<>(combinators.values());
            outermostFirst.sort(Comparator.comparingInt(combinator -> combinator.depth));
            for (Combinator combinator : outermostFirst) {
                if (overmatchedOneOfs.contains(combinator.key)) {
                    // more than one alternative matched, so what the others lack is beside the point
                    for (List<Member> members : combinator.alternatives.values()) {
                        for (Member member : members) {
                            removed[member.error] = true;
                        }
                    }
                } else {
                    choose(combinator, unmatchedOneOfs.get(combinator.key), type);
                }
            }
            for (int i = 0; i < errors.size(); i++) {
                Error error = errors.get(i);
                if (!removed[i] && suggested[i] != null) {
                    suggestions.put(NetworkntSchemaProblems.location(error.getInstanceLocation().append(shorten(error.getProperty(), MAX_VALUE_CHARACTERS))), "did you mean " + SchemaProblems.quote(suggested[i]) + "?");
                    suggestedFields.add(NetworkntSchemaProblems.location(error.getInstanceLocation().append(suggested[i])));
                }
            }
        }

        private void choose(Combinator combinator, Integer unmatchedOneOf, Class<?> type) {
            Map<Integer, List<Member>> alternatives = new TreeMap<>();
            for (Map.Entry<Integer, List<Member>> alternative : combinator.alternatives.entrySet()) {
                for (Member member : alternative.getValue()) {
                    if (!removed[member.error]) {
                        alternatives.computeIfAbsent(alternative.getKey(), index -> new ArrayList<>()).add(member);
                    }
                }
            }
            if (alternatives.isEmpty()) {
                return;
            }
            // the summary says only that no alternative matched; the closest alternative's problems say why
            if (unmatchedOneOf != null) {
                removed[unmatchedOneOf] = true;
            }
            if (alternatives.size() == 1) {
                return;
            }
            int[] best = null;
            List<List<Member>> closest = new ArrayList<>();
            List<Integer> closestIndexes = new ArrayList<>();
            for (Map.Entry<Integer, List<Member>> alternative : alternatives.entrySet()) {
                int[] distance = distance(alternative.getValue());
                int compared = best == null ? -1 : compare(distance, best);
                if (compared < 0) {
                    best = distance;
                    closest.clear();
                    closestIndexes.clear();
                }
                if (compared <= 0) {
                    closest.add(alternative.getValue());
                    closestIndexes.add(alternative.getKey());
                }
            }
            for (List<Member> members : alternatives.values()) {
                if (!closest.contains(members)) {
                    for (Member member : members) {
                        removed[member.error] = true;
                    }
                }
            }
            if (closest.size() > 1) {
                tie(combinator, closest, closestIndexes, alternatives.size(), unmatchedOneOf, type);
            }
        }

        /**
         * How far one alternative is from the value, compared in order: whether the value is not what the
         * alternative allows at all (such as the wrong type), how many of the value's fields it does not declare and
         * that are not a misspelling of one it does, how many fields it requires that the value lacks (other than
         * one a misspelt field would supply), and how many fields are misspelt. Problems inside the value are not
         * counted, because nested alternatives are not yet pruned, so alternatives equal on these are a tie.
         */
        private int[] distance(List<Member> members) {
            int wrongValue = 0;
            int unknownFields = 0;
            int missing = 0;
            int misspelt = 0;
            Set<String> misspellingsOf = new HashSet<>();
            for (Member member : members) {
                if (member.atAlternative && suggested[member.error] != null) {
                    misspellingsOf.add(suggested[member.error]);
                }
            }
            for (Member member : members) {
                String keyword = errors.get(member.error).getKeyword();
                if (!member.atAlternative) {
                    continue;
                }
                if (WRONG_VALUE_KEYWORDS.contains(keyword)) {
                    wrongValue++;
                } else if (UNKNOWN_FIELD_KEYWORDS.contains(keyword)) {
                    if (suggested[member.error] == null) {
                        unknownFields++;
                    } else {
                        misspelt++;
                    }
                } else if ("required".equals(keyword) && !misspellingsOf.contains(errors.get(member.error).getProperty())) {
                    missing++;
                }
            }
            return new int[]{wrongValue, unknownFields, missing, misspelt};
        }

        private static int compare(int[] left, int[] right) {
            for (int i = 0; i < left.length; i++) {
                if (left[i] != right[i]) {
                    return Integer.compare(left[i], right[i]);
                }
            }
            return 0;
        }

        /**
         * Alternatives equally close: one that each lacks a single field becomes one "add one of" problem, one that
         * each is a single wrong type becomes one problem listing every type, and otherwise a summary says the
         * problems listed belong to different alternatives, and each of those problems says which.
         */
        private void tie(Combinator combinator, List<List<Member>> closest, List<Integer> indexes, int alternatives, Integer unmatchedOneOf, Class<?> type) {
            NodePath instance = combinator.key.instance;
            String location = NetworkntSchemaProblems.location(instance);
            if (allSingle(closest, "required")) {
                List<String> fields = new ArrayList<>();
                List<String> fieldLocations = new ArrayList<>();
                for (List<Member> members : closest) {
                    Error error = errors.get(members.get(0).error);
                    removed[members.get(0).error] = true;
                    fields.add(shorten(String.valueOf(error.getProperty()), MAX_VALUE_CHARACTERS));
                    fieldLocations.add(NetworkntSchemaProblems.location(instance.append(String.valueOf(error.getProperty()))));
                }
                String message;
                if (Expectation.class.equals(type) && combinator.depth == 0 && combinator.anyOf) {
                    message = "the expectation has no action, add one of " + list(fields);
                } else {
                    message = "required field is missing, add " + (combinator.anyOf ? "one of " : "exactly one of ") + list(fields);
                }
                added.add(SchemaProblem.problem(Kind.REQUIRED, message)
                    .keyword(combinator.anyOf ? "anyOf" : "oneOf")
                    .location(location)
                    .pointer(NetworkntSchemaProblems.pointer(instance))
                    .expected(String.join(", ", fields))
                    .build());
                addedFields.add(fieldLocations);
            } else if (allSingle(closest, "type")) {
                typeAlternatives.add(location);
            } else {
                int count = alternatives;
                if (unmatchedOneOf != null && errors.get(unmatchedOneOf).getSchemaNode() != null && errors.get(unmatchedOneOf).getSchemaNode().isArray()) {
                    count = errors.get(unmatchedOneOf).getSchemaNode().size();
                }
                added.add(SchemaProblem.problem(combinator.anyOf ? Kind.ANY_OF : Kind.ONE_OF, "must match " + (combinator.anyOf ? "at least one" : "exactly one") + " of " + count
                        + " alternatives, matched none; fix the problems listed for one of the " + closest.size() + " closest")
                    .keyword(combinator.anyOf ? "anyOf" : "oneOf")
                    .location(location)
                    .pointer(NetworkntSchemaProblems.pointer(instance))
                    .build());
                addedFields.add(Collections.emptyList());
                for (int i = 0; i < closest.size(); i++) {
                    String title = title(combinator, indexes.get(i), errors.get(closest.get(i).get(0).error));
                    String label = title == null ? "alternative " + (indexes.get(i) + 1) + " of " + count : "as " + (title.matches("(?i)[aeiou].*") ? "an " : "a ") + title;
                    // ties are settled outermost first, so an inner tie's label replaces an outer one's
                    Label alternative = new Label(label, indexes.get(i));
                    labelIndexes.putIfAbsent(label, indexes.get(i));
                    for (Member member : closest.get(i)) {
                        alternativeOf.put(errors.get(member.error), alternative);
                    }
                }
            }
        }

        /**
         * The {@code title} of alternative {@code index} of {@code combinator}, read from {@code root} along
         * {@code error}'s evaluation path, following {@code $ref}s within it; null when it has none or is elsewhere.
         */
        private String title(Combinator combinator, int index, Error error) {
            JsonNode document = root == null ? null : root.getSchemaNode();
            JsonNode node = document;
            Object[] elements = NetworkntSchemaProblems.elements(error.getEvaluationPath());
            for (int i = 0; i <= combinator.depth && node != null; i++) {
                node = "$ref".equals(elements[i]) ? referenced(document, node) : elements[i] instanceof Integer ? node.get((Integer) elements[i]) : node.get(String.valueOf(elements[i]));
            }
            node = node == null ? null : node.get(index);
            for (int hops = 0; node != null && node.get("title") == null && node.has("$ref") && hops < 8; hops++) {
                node = referenced(document, node);
            }
            JsonNode title = node == null ? null : node.get("title");
            return title != null && title.isString() ? title.stringValue() : null;
        }

        @Override
        public SchemaProblem labelled(Error error, SchemaProblem problem) {
            Label alternative = alternativeOf.get(error);
            return alternative == null ? problem : problem.toBuilder().branch(alternative.text, alternative.index).build();
        }

        private boolean allSingle(List<List<Member>> closest, String keyword) {
            for (List<Member> members : closest) {
                if (members.size() != 1 || !members.get(0).atAlternative || !keyword.equals(errors.get(members.get(0).error).getKeyword())) {
                    return false;
                }
            }
            return true;
        }

        private List<Error> kept() {
            List<Error> kept = new ArrayList<>(errors.size());
            for (int i = 0; i < errors.size(); i++) {
                if (!removed[i]) {
                    kept.add(errors.get(i));
                }
            }
            return kept;
        }

        @Override
        public List<SchemaProblem> refine(List<SchemaProblem> problems) {
            problems = withOneLinePerProblem(problems);
            List<SchemaProblem> refined = new ArrayList<>(problems.size() + added.size());
            Map<String, Integer> types = new HashMap<>();
            for (SchemaProblem problem : problems) {
                String location = problem.getLocation();
                if (problem.getKind() == Kind.TYPE && typeAlternatives.contains(location)) {
                    String key = location + "|" + problem.getFound();
                    Integer at = types.get(key);
                    if (at != null) {
                        refined.set(at, withTypesOf(refined.get(at), problem));
                        continue;
                    }
                    types.put(key, refined.size());
                } else if (problem.getKind() == Kind.NOT_ALLOWED && problem.getHint() == null && suggestions.containsKey(location)) {
                    problem = problem.toBuilder().hint(suggestions.get(location)).build();
                } else if ("required".equals(problem.getKeyword()) && suggestedFields.contains(location)) {
                    // the misspelt field that suggests it says how to add it
                    continue;
                }
                refined.add(problem);
            }
            for (int i = 0; i < added.size(); i++) {
                if (Collections.disjoint(addedFields.get(i), suggestedFields)) {
                    refined.add(added.get(i));
                }
            }
            return refined;
        }

        /**
         * {@code problems} with the same problem in several tied alternatives given once, naming each of them.
         */
        private List<SchemaProblem> withOneLinePerProblem(List<SchemaProblem> problems) {
            List<SchemaProblem> merged = new ArrayList<>(problems.size());
            Map<String, Integer> labelled = new HashMap<>();
            for (SchemaProblem problem : problems) {
                if (problem.getBranch() != null) {
                    String key = problem.getLocation() + "\n" + problem.getMessage() + "\n" + problem.getHint();
                    Integer at = labelled.get(key);
                    if (at != null) {
                        SchemaProblem first = merged.get(at);
                        if (first.getBranch().length() < MAX_LABEL_CHARACTERS) {
                            int firstIndex = labelIndexes.getOrDefault(first.getBranch(), 0);
                            int index = labelIndexes.getOrDefault(problem.getBranch(), 0);
                            String branch = firstIndex <= index ? first.getBranch() + " or " + problem.getBranch() : problem.getBranch() + " or " + first.getBranch();
                            labelIndexes.putIfAbsent(branch, Math.min(firstIndex, index));
                            merged.set(at, first.toBuilder().branch(branch, Math.min(firstIndex, index)).build());
                        }
                        continue;
                    }
                    labelled.put(key, merged.size());
                }
                merged.add(problem);
            }
            return merged;
        }
    }

    private static SchemaProblem withTypesOf(SchemaProblem problem, SchemaProblem other) {
        Set<String> types = new LinkedHashSet<>();
        for (SchemaProblem each : List.of(problem, other)) {
            if (each.getExpected() != null) {
                types.addAll(List.of(each.getExpected().split(", ")));
            }
        }
        List<String> described = new ArrayList<>();
        for (String type : types) {
            described.add(NetworkntSchemaProblems.withArticle(type));
        }
        return problem.toBuilder()
            .expected(String.join(", ", types))
            .message("expected " + list(described) + (problem.getFound() == null ? "" : ", found " + problem.getFound()))
            .build();
    }

    private static String list(List<String> items) {
        if (items.size() <= 1) {
            return String.join("", items);
        }
        return String.join(", ", items.subList(0, items.size() - 1)) + " or " + items.get(items.size() - 1);
    }

    private static boolean matchedNone(Error error) {
        Object[] arguments = error.getArguments();
        return arguments == null || arguments.length == 0 || "0".equals(String.valueOf(arguments[0]));
    }

    /**
     * The schema {@code node}'s {@code $ref} points to within {@code document}, or null when it points elsewhere.
     */
    private static JsonNode referenced(JsonNode document, JsonNode node) {
        JsonNode ref = node.get("$ref");
        if (ref == null || !ref.isString() || !ref.stringValue().startsWith("#")) {
            return null;
        }
        JsonNode target = document.at(ref.stringValue().substring(1));
        return target == null || target.isMissingNode() ? null : target;
    }

    /**
     * {@code path}'s ancestors by how many elements they keep: {@code [n]} is the path of its first n elements.
     */
    private static NodePath[] prefixes(NodePath path, int names) {
        NodePath[] prefixes = new NodePath[names + 1];
        for (int n = names; n >= 0; n--, path = path.getParent()) {
            prefixes[n] = path;
        }
        return prefixes;
    }

    /**
     * {@code path} and its ancestors, nearest first, ending with the root.
     */
    private static List<NodePath> ancestors(NodePath path) {
        List<NodePath> ancestors = new ArrayList<>();
        for (; path != null; path = path.getParent()) {
            ancestors.add(path);
        }
        return ancestors;
    }

    /**
     * The fields the object schema holding {@code error}'s keyword declares, read from {@code root} along the error's
     * schema location; empty when that location is in another document.
     */
    private static Collection<String> declaredFields(Schema root, Error error) {
        SchemaLocation location = error.getSchemaLocation();
        if (root == null || root.getSchemaNode() == null || location == null || location.getFragment() == null
            || (root.getSchemaLocation() != null && !Objects.equals(root.getSchemaLocation().getAbsoluteIri(), location.getAbsoluteIri()))) {
            return Collections.emptyList();
        }
        NodePath fragment = location.getFragment();
        JsonNode node = root.getSchemaNode();
        for (int i = 0; i < fragment.getNameCount() - 1 && node != null; i++) {
            Object element = fragment.getElement(i);
            node = element instanceof Integer ? node.get((Integer) element) : node.get(String.valueOf(element));
        }
        JsonNode properties = node == null ? null : node.get("properties");
        return properties != null && properties.isObject() ? properties.propertyNames() : Collections.emptyList();
    }

    /**
     * The declared field {@code name} is most likely a misspelling of, ignoring case: the one fewest edits away, if
     * within a few edits, and not already in {@code instance}; null when none is.
     */
    static String closestName(String name, Collection<String> declared, JsonNode instance) {
        if (name.length() > MAX_SUGGESTED_NAME_CHARACTERS) {
            return null;
        }
        int allowed = name.length() <= 4 ? 1 : name.length() <= 8 ? 2 : 3;
        String closest = null;
        int fewest = allowed + 1;
        for (String candidate : declared) {
            if (Math.abs(candidate.length() - name.length()) >= fewest || (instance != null && instance.isObject() && instance.has(candidate))) {
                continue;
            }
            int edits = edits(name.toLowerCase(Locale.ROOT), candidate.toLowerCase(Locale.ROOT));
            if (edits < fewest) {
                fewest = edits;
                closest = candidate;
            }
        }
        return closest;
    }

    /**
     * The edits (insert, delete, replace, or swap two adjacent characters) that turn {@code left} into {@code right}.
     */
    private static int edits(String left, String right) {
        int[][] edits = new int[left.length() + 1][right.length() + 1];
        for (int i = 0; i <= left.length(); i++) {
            edits[i][0] = i;
        }
        for (int j = 0; j <= right.length(); j++) {
            edits[0][j] = j;
        }
        for (int i = 1; i <= left.length(); i++) {
            for (int j = 1; j <= right.length(); j++) {
                int cost = left.charAt(i - 1) == right.charAt(j - 1) ? 0 : 1;
                edits[i][j] = Math.min(Math.min(edits[i - 1][j] + 1, edits[i][j - 1] + 1), edits[i - 1][j - 1] + cost);
                if (i > 1 && j > 1 && left.charAt(i - 1) == right.charAt(j - 2) && left.charAt(i - 2) == right.charAt(j - 1)) {
                    edits[i][j] = Math.min(edits[i][j], edits[i - 2][j - 2] + 1);
                }
            }
        }
        return edits[left.length()][right.length()];
    }

    /**
     * One {@code oneOf} or {@code anyOf} applied to one value: the schema path to the keyword and the value's location.
     */
    private static final class Key {
        private final NodePath combinator;
        private final NodePath instance;

        private Key(NodePath combinator, NodePath instance) {
            this.combinator = combinator;
            this.instance = instance;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key && combinator.equals(((Key) other).combinator) && instance.equals(((Key) other).instance);
        }

        @Override
        public int hashCode() {
            return 31 * combinator.hashCode() + instance.hashCode();
        }
    }

    /**
     * Which alternative of a tie a problem belongs to, as its report line says it, and that alternative's index.
     */
    private static final class Label {
        private final String text;
        private final int index;

        private Label(String text, int index) {
            this.text = text;
            this.index = index;
        }
    }

    private static final class Combinator {
        private final Key key;
        private final int depth;
        private final boolean anyOf;
        private final Map<Integer, List<Member>> alternatives = new TreeMap<>();

        private Combinator(Key key, int depth, boolean anyOf) {
            this.key = key;
            this.depth = depth;
            this.anyOf = anyOf;
        }

        private void add(int alternative, Member member) {
            alternatives.computeIfAbsent(alternative, index -> new ArrayList<>()).add(member);
        }
    }

    private static final class Member {
        private final int error;
        private final boolean atAlternative;

        private Member(int error, boolean atAlternative) {
            this.error = error;
            this.atAlternative = atAlternative;
        }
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
