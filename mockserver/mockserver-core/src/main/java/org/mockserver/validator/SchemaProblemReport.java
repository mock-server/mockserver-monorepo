package org.mockserver.validator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.validator.jsonschema.JsonSchemaValidator.raiseLimitToShowMore;

/**
 * The problems one schema check found, ordered and limited for display, and the text every surface has always
 * shown for them: {@code N errors:} then one {@code  - <location>: <message>} line per problem, so callers that
 * parse that envelope keep working.
 */
public final class SchemaProblemReport {

    /**
     * The most problems a report lists; the rest are counted in its last line.
     */
    public static final int MAX_PROBLEMS_SHOWN = 25;

    private static final SchemaProblemReport VALID = new SchemaProblemReport(Collections.emptyList(), 0, 0, 0, null, false);

    // summaries (oneOf, anyOf) before the alternatives they summarise; problems with no location last
    private static final Comparator<SchemaProblem> ORDER = Comparator
        .comparing((SchemaProblem problem) -> problem.getLocation() == null ? 1 : 0)
        .thenComparing(problem -> problem.getLocation() == null ? "" : problem.getLocation(), SchemaProblemReport::compareLocations)
        .thenComparing(problem -> problem.getKind() == SchemaProblem.Kind.ONE_OF || problem.getKind() == SchemaProblem.Kind.ANY_OF ? 0 : 1)
        .thenComparing(SchemaProblem::getBranchIndex)
        .thenComparing(SchemaProblem::line);

    /**
     * Orders locations as text, except that runs of digits compare by value, so {@code $[2]} comes before {@code $[10]}.
     */
    static int compareLocations(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            char a = left.charAt(i);
            char b = right.charAt(j);
            if (Character.isDigit(a) && Character.isDigit(b)) {
                int endA = i;
                while (endA < left.length() && Character.isDigit(left.charAt(endA))) {
                    endA++;
                }
                int endB = j;
                while (endB < right.length() && Character.isDigit(right.charAt(endB))) {
                    endB++;
                }
                int startA = i;
                while (startA < endA - 1 && left.charAt(startA) == '0') {
                    startA++;
                }
                int startB = j;
                while (startB < endB - 1 && right.charAt(startB) == '0') {
                    startB++;
                }
                int lengths = Integer.compare(endA - startA, endB - startB);
                if (lengths != 0) {
                    return lengths;
                }
                for (int k = 0; k < endA - startA; k++) {
                    int digit = Character.compare(left.charAt(startA + k), right.charAt(startB + k));
                    if (digit != 0) {
                        return digit;
                    }
                }
                i = endA;
                j = endB;
            } else {
                if (a != b) {
                    return Character.compare(a, b);
                }
                i++;
                j++;
            }
        }
        return Integer.compare(left.length() - i, right.length() - j);
    }

    private final List<SchemaProblem> problems;
    private final long notShownOverDisplayLimit;
    private final long notShownOverCharacterLimit;
    private final long maxCharacters;
    private final String notReported;
    private final boolean stoppedEarly;

    private SchemaProblemReport(List<SchemaProblem> problems, long notShownOverDisplayLimit, long notShownOverCharacterLimit, long maxCharacters, String notReported, boolean stoppedEarly) {
        this.problems = problems;
        this.notShownOverDisplayLimit = notShownOverDisplayLimit;
        this.notShownOverCharacterLimit = notShownOverCharacterLimit;
        this.maxCharacters = maxCharacters;
        this.notReported = notReported;
        this.stoppedEarly = stoppedEarly;
    }

    public static SchemaProblemReport valid() {
        return VALID;
    }

    /**
     * A failed check whose problems were not built, because only whether the document is valid was needed.
     */
    public static SchemaProblemReport notReported(String text) {
        return new SchemaProblemReport(Collections.emptyList(), 0, 0, 0, text, false);
    }

    public static SchemaProblemReport of(SchemaProblem problem) {
        return new SchemaProblemReport(Collections.singletonList(problem), 0, 0, 0, null, false);
    }

    /**
     * {@code problems} without repeats, in display order, keeping the first {@link #MAX_PROBLEMS_SHOWN}.
     *
     * @param notFormatted  problems found but never built because the text built reached {@code maxCharacters}
     * @param maxCharacters the limit that left {@code notFormatted} out, named in the report's last line
     */
    public static SchemaProblemReport of(List<SchemaProblem> problems, long notFormatted, long maxCharacters) {
        if (problems.isEmpty() && notFormatted == 0) {
            return VALID;
        }
        Map<String, SchemaProblem> distinct = new LinkedHashMap<>();
        for (SchemaProblem problem : problems) {
            distinct.putIfAbsent(problem.line(), problem);
        }
        List<SchemaProblem> ordered = new ArrayList<>(distinct.values());
        ordered.sort(ORDER);
        long overDisplayLimit = 0;
        if (ordered.size() > MAX_PROBLEMS_SHOWN) {
            overDisplayLimit = ordered.size() - MAX_PROBLEMS_SHOWN;
            ordered = new ArrayList<>(ordered.subList(0, MAX_PROBLEMS_SHOWN));
        }
        return new SchemaProblemReport(Collections.unmodifiableList(ordered), overDisplayLimit, notFormatted, maxCharacters, null, false);
    }

    /**
     * This report, for a check that stopped once it had found this many errors rather than check the whole
     * document, so its last line says there may be more; a valid report is returned as it is.
     */
    public SchemaProblemReport stoppedEarly() {
        if (isValid() || notReported != null) {
            return this;
        }
        return new SchemaProblemReport(problems, notShownOverDisplayLimit, notShownOverCharacterLimit, maxCharacters, null, true);
    }

    /**
     * True when the check stopped before the end of the document, so it may have more errors than this counts.
     */
    public boolean isStoppedEarly() {
        return stoppedEarly;
    }

    /**
     * True when the document passed the check.
     */
    public boolean isValid() {
        return notReported == null && problems.isEmpty() && notShownOverDisplayLimit == 0 && notShownOverCharacterLimit == 0;
    }

    /**
     * The problems shown, in display order; empty when none were built.
     */
    public List<SchemaProblem> getProblems() {
        return problems;
    }

    /**
     * How many problems the check found, shown or not.
     */
    public long getErrorCount() {
        return problems.size() + notShownOverDisplayLimit + notShownOverCharacterLimit;
    }

    /**
     * This report with each problem replaced by what {@code reword} gives for it, or left out where that is
     * {@code null}; the problems not shown are still counted, and a failed check never becomes a valid one.
     */
    public SchemaProblemReport map(Function<SchemaProblem, SchemaProblem> reword) {
        List<SchemaProblem> mapped = new ArrayList<>(problems.size());
        for (SchemaProblem problem : problems) {
            SchemaProblem reworded = reword.apply(problem);
            if (reworded != null) {
                mapped.add(reworded);
            }
        }
        if (mapped.isEmpty() || mapped.equals(problems)) {
            return this;
        }
        return new SchemaProblemReport(Collections.unmodifiableList(mapped), notShownOverDisplayLimit, notShownOverCharacterLimit, maxCharacters, notReported, stoppedEarly);
    }

    public boolean has(SchemaProblem.Kind kind) {
        for (SchemaProblem problem : problems) {
            if (problem.getKind() == kind) {
                return true;
            }
        }
        return false;
    }

    /**
     * This report with each location given relative to {@code root} instead of the document ({@code $}), so a
     * header value's problems read {@code X-Count: ...} rather than {@code $: ...}.
     */
    public SchemaProblemReport under(String root) {
        if (problems.isEmpty()) {
            return this;
        }
        List<SchemaProblem> relocated = new ArrayList<>(problems.size());
        for (SchemaProblem problem : problems) {
            String location = problem.getLocation();
            if (location == null) {
                relocated.add(problem.toBuilder().location(root).build());
            } else if (location.startsWith("$")) {
                relocated.add(problem.toBuilder().location(root + location.substring(1)).build());
            } else {
                relocated.add(problem);
            }
        }
        return new SchemaProblemReport(Collections.unmodifiableList(relocated), notShownOverDisplayLimit, notShownOverCharacterLimit, maxCharacters, notReported, stoppedEarly);
    }

    /**
     * The report as text: empty when valid, otherwise {@code N errors:} and one {@code  - } line per problem.
     */
    public String text() {
        return text(null);
    }

    /**
     * As {@link #text()}, with {@code footer} after a blank line when the report is not empty.
     */
    public String text(String footer) {
        if (notReported != null) {
            return notReported;
        }
        if (isValid()) {
            return "";
        }
        long errorCount = getErrorCount();
        StringBuilder text = new StringBuilder();
        text.append(errorCount).append(errorCount > 1 ? " errors:" : " error:");
        for (SchemaProblem problem : problems) {
            text.append(NEW_LINE).append(" - ").append(problem.line());
        }
        long notShown = notShownOverDisplayLimit + notShownOverCharacterLimit;
        if (notShown > 0) {
            text.append(NEW_LINE).append(" - ").append(notShown).append(problems.isEmpty() ? " error" : " more error").append(notShown > 1 ? "s" : "").append(" not shown");
            // raising the limit shows more only when the limit, not the display cap, left problems out
            if (notShownOverCharacterLimit > 0 && notShownOverDisplayLimit == 0 && problems.size() < MAX_PROBLEMS_SHOWN) {
                text.append(", ").append(raiseLimitToShowMore(maxCharacters));
            }
        }
        if (stoppedEarly) {
            text.append(notShown > 0 ? "; " : NEW_LINE + " - ").append("checking stopped after ").append(errorCount).append(errorCount > 1 ? " errors" : " error").append(", so there may be more");
        }
        if (footer != null) {
            text.append(NEW_LINE).append(NEW_LINE).append(footer);
        }
        return text.toString();
    }

    @Override
    public String toString() {
        return text();
    }
}
