package org.mockserver.openapi.examples;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Checks a schema's {@code pattern} against a generated value within a budget of character reads, because a
 * spec's pattern can backtrack exponentially ({@code ^([a-z]+ ?){1,40}\.$} on a long value). The budget counts
 * reads rather than time, so whether a check finishes, and so the example, is the same on every run and does
 * not depend on how loaded the machine is.
 */
final class BoundedPattern {

    /** the most character reads, or estimated steps that read nothing, one check may take */
    static final long READS_PER_CHECK = 1_000_000L;
    /** the most all the pattern checks of one generation run may take */
    static final long READS_PER_RUN = 10 * READS_PER_CHECK;
    /** the most character reads all the pattern checks of one import may take, across all its runs */
    static final long READS_PER_IMPORT = 10 * READS_PER_RUN;

    /** for a pattern that is not run at all: too long, or its counted repeats could loop past the budget */
    private static final Compiled TOO_COSTLY = new Compiled(Pattern.compile("(?!)"), Long.MAX_VALUE);
    private static final int MAX_CACHED_PATTERNS = 512;
    // as SampleDataGenerator's regexify cache; a longer pattern is never run, so it never needs caching
    static final int MAX_PATTERN_LENGTH = 1024;
    // the longest "n,m" of a counted repeat that is analysed, past which the repeat counts as unbounded
    private static final int MAX_REPEAT_BOUNDS_LENGTH = 40;
    private static final Map<String, Optional<Compiled>> COMPILED = new ConcurrentHashMap<>();
    // for tests only, per thread so no other thread's work is counted: checks refused up front, and checks run
    private static final ThreadLocal<long[]> COUNTS = ThreadLocal.withInitial(() -> new long[2]);

    /** a compiled pattern with its {@link #repetitionCost} */
    record Compiled(Pattern pattern, long repetitionCost) {
    }

    private BoundedPattern() {
    }

    /**
     * The character reads left to the pattern checks of one run, and of the import the run is part of. Only
     * one thread uses it, and every check spends it in the same order, so the outcome is repeatable.
     */
    static final class Reads {
        private long left;
        private final Reads total;

        Reads(long left, Reads total) {
            this.left = left;
            this.total = total;
        }

        static Reads forRun() {
            return new Reads(READS_PER_RUN, null);
        }

        long left() {
            return total == null ? left : Math.min(left, total.left());
        }

        void spend(long reads) {
            left -= reads;
            if (total != null) {
                total.spend(reads);
            }
        }
    }

    /**
     * @return {@code regex} compiled, from a cache; one that is never run (see {@link #find}) when it is over
     * 1,024 characters or its {@link #repetitionCost} is over {@link #READS_PER_CHECK}; {@code null} when Java
     * cannot compile it
     */
    static Compiled compile(String regex) {
        if (regex.length() > MAX_PATTERN_LENGTH) {
            return TOO_COSTLY;
        }
        Optional<Compiled> compiled = COMPILED.get(regex);
        if (compiled == null) {
            try {
                Pattern pattern = Pattern.compile(regex);
                long cost = repetitionCost(regex);
                compiled = Optional.of(cost > READS_PER_CHECK ? TOO_COSTLY : new Compiled(pattern, cost));
            } catch (PatternSyntaxException | StackOverflowError unsupported) {
                compiled = Optional.empty();
            }
            if (COMPILED.size() >= MAX_CACHED_PATTERNS) {
                COMPILED.clear();
            }
            COMPILED.put(regex, compiled);
        }
        return compiled.orElse(null);
    }

    /**
     * Whether {@code pattern}, which JSON Schema does not anchor, finds a match in {@code value}.
     *
     * The check is charged the larger of the characters it reads and the steps it can take reading nothing,
     * the pattern's {@link #repetitionCost} at each of the {@code value.length() + 1} places find starts from;
     * when that estimate is already over the limit the pattern is not run.
     *
     * @param reads the reads left to spend, which this check reduces by what it is charged
     * @return {@code null} when the check ran out of reads or overflowed the stack, or the pattern is too
     * costly to run, so the answer is unknown
     */
    static Boolean find(Compiled compiled, String value, Reads reads) {
        long limit = Math.min(reads.left(), READS_PER_CHECK);
        if (limit <= 0 || compiled == TOO_COSTLY) {
            return null;
        }
        long withoutReading = saturatedMultiply(compiled.repetitionCost(), value.length() + 1L);
        if (withoutReading > limit) {
            COUNTS.get()[0]++;
            reads.spend(limit);
            return null;
        }
        CountedSequence counted = new CountedSequence(value, limit, Math.max(1, compiled.repetitionCost()), new long[1]);
        COUNTS.get()[1]++;
        try {
            return compiled.pattern().matcher(counted).find();
        } catch (ReadsExceeded | StackOverflowError unknown) {
            // java.util.regex also recurses per repetition, so a long value can overflow the stack first
            return null;
        } finally {
            reads.spend(Math.min(Math.max(counted.used[0], withoutReading), limit));
        }
    }

    /** for tests: @return how many checks this thread has refused, and charged in full, without running java.util.regex */
    static long checksRefusedUpFront() {
        return COUNTS.get()[0];
    }

    /** for tests: @return how many checks this thread has run with java.util.regex */
    static long checksRun() {
        return COUNTS.get()[1];
    }

    /**
     * The cost of {@code regex} when it is in the subset of java.util.regex that this class runs, else
     * {@link Long#MAX_VALUE}, so it is never run. The subset is: literals; escaped punctuation; the escapes
     * {@code \d \D \w \W \s \S \t \n \r \f \e}, {@code \p{..}}, and hex escapes with {@code u} or {@code x}; the anchors
     * {@code ^ $ \b \B \A \z \Z}; {@code .}; character classes holding only those, with no nested {@code [},
     * {@code &&}, {@code \Q} or {@code \c}; groups {@code (} and {@code (?:}; alternation; and one quantifier
     * per atom, none on a group that holds a quantifier. It also refuses choices that can succeed without
     * reading, which can backtrack exponentially without a read to charge: an alternation with an alternative
     * that can match empty, such as {@code (?:|a)} or {@code (?:^|a)}, and a repeat whose count can vary, such
     * as {@code ?}, {@code *}, {@code +} or <code>{0,n}</code>, over an atom that can match empty, such as
     * {@code (?:)}, {@code ()} or {@code (^)}. The cost is the sum of the atoms, with a counted repeat
     * multiplying by its larger bound. It is an estimate of the work per read, used to charge each read and
     * each starting place, not a proof of the steps a match takes.
     */
    static long repetitionCost(String regex) {
        Deque<long[]> groups = new ArrayDeque<>();
        long[] group = newGroup();
        int length = regex.length();
        int index = 0;
        while (index < length) {
            char character = regex.charAt(index);
            int next;
            switch (character) {
                case '\\' -> {
                    next = escapeEnd(regex, index, false);
                    if (next < 0) {
                        return Long.MAX_VALUE;
                    }
                    boolean anchor = "bBAzZ".indexOf(regex.charAt(index + 1)) >= 0;
                    atom(group, 1, false, !anchor, anchor);
                }
                case '[' -> {
                    next = classEnd(regex, index);
                    if (next < 0) {
                        return Long.MAX_VALUE;
                    }
                    atom(group, 1, false, true, false);
                }
                case '(' -> {
                    if (index + 1 < length && regex.charAt(index + 1) == '?') {
                        if (index + 2 >= length || regex.charAt(index + 2) != ':') {
                            return Long.MAX_VALUE;
                        }
                        next = index + 3;
                    } else {
                        next = index + 1;
                    }
                    groups.push(group);
                    group = newGroup();
                }
                case ')' -> {
                    if (groups.isEmpty()) {
                        return Long.MAX_VALUE;
                    }
                    if (group[ALTERNATIVE_COUNT] > 0 && group[SEQUENCE_NULLABLE] != 0) {
                        return Long.MAX_VALUE;
                    }
                    long cost = Math.max(1, saturatedAdd(group[ALTERNATIVES], group[SEQUENCE]));
                    boolean holdsQuantifier = group[HOLDS_QUANTIFIER] != 0;
                    boolean nullable = group[ALTERNATIVE_COUNT] == 0 && group[SEQUENCE_NULLABLE] != 0;
                    group = groups.pop();
                    atom(group, cost, holdsQuantifier, true, nullable);
                    next = index + 1;
                }
                case '|' -> {
                    if (group[SEQUENCE_NULLABLE] != 0) {
                        return Long.MAX_VALUE;
                    }
                    group[ALTERNATIVES] = saturatedAdd(group[ALTERNATIVES], group[SEQUENCE]);
                    group[SEQUENCE] = 0;
                    group[LAST_QUANTIFIABLE] = 0;
                    group[SEQUENCE_NULLABLE] = 1;
                    group[ALTERNATIVE_COUNT]++;
                    next = index + 1;
                }
                case '*', '+', '?', '{' -> {
                    long bound = 1;
                    long minimum = character == '+' ? 1 : 0;
                    boolean fixed = false;
                    next = index + 1;
                    if (character == '{') {
                        int close = closingBrace(regex, index);
                        String bounds = close > 0 ? regex.substring(index + 1, close) : "";
                        bound = close > 0 ? repeatBound(bounds) : -1;
                        String lower = bounds.indexOf(',') < 0 ? bounds : bounds.substring(0, bounds.indexOf(','));
                        minimum = bound < 0 ? 0 : lower.length() > 18 ? Long.MAX_VALUE : Long.parseLong(lower);
                        fixed = bounds.indexOf(',') < 0 || bound == minimum && !bounds.endsWith(",");
                        next = close + 1;
                    }
                    if (bound < 0 || group[LAST_QUANTIFIABLE] == 0 || group[LAST_HOLDS_QUANTIFIER] != 0 || (group[LAST_NULLABLE] != 0 && !fixed)) {
                        return Long.MAX_VALUE;
                    }
                    group[SEQUENCE_NULLABLE] = group[NULLABLE_BEFORE_LAST] != 0 && (minimum == 0 || group[LAST_NULLABLE] != 0) ? 1 : 0;
                    long repeated = saturatedMultiply(group[LAST_COST], Math.max(1, bound));
                    group[SEQUENCE] = saturatedAdd(group[SEQUENCE] - group[LAST_COST], repeated);
                    group[HOLDS_QUANTIFIER] = 1;
                    group[LAST_QUANTIFIABLE] = 0;
                    if (next < length && (regex.charAt(next) == '?' || regex.charAt(next) == '+')) {
                        next++;
                    }
                }
                case '^', '$' -> {
                    atom(group, 1, false, false, true);
                    next = index + 1;
                }
                default -> {
                    atom(group, 1, false, true, false);
                    next = index + 1;
                }
            }
            index = next;
        }
        if (!groups.isEmpty() || (group[ALTERNATIVE_COUNT] > 0 && group[SEQUENCE_NULLABLE] != 0)) {
            return Long.MAX_VALUE;
        }
        return saturatedAdd(group[ALTERNATIVES], group[SEQUENCE]);
    }

    private static final int ALTERNATIVES = 0;
    private static final int SEQUENCE = 1;
    private static final int LAST_COST = 2;
    private static final int LAST_QUANTIFIABLE = 3;
    private static final int LAST_HOLDS_QUANTIFIER = 4;
    private static final int HOLDS_QUANTIFIER = 5;
    // whether the current alternative so far, and before its last atom, can match empty; 1 for an empty one
    private static final int SEQUENCE_NULLABLE = 6;
    private static final int NULLABLE_BEFORE_LAST = 7;
    private static final int LAST_NULLABLE = 8;
    private static final int ALTERNATIVE_COUNT = 9;

    private static long[] newGroup() {
        long[] group = new long[10];
        group[SEQUENCE_NULLABLE] = 1;
        return group;
    }

    private static void atom(long[] group, long cost, boolean holdsQuantifier, boolean quantifiable, boolean nullable) {
        group[NULLABLE_BEFORE_LAST] = group[SEQUENCE_NULLABLE];
        group[SEQUENCE_NULLABLE] = group[SEQUENCE_NULLABLE] != 0 && nullable ? 1 : 0;
        group[LAST_NULLABLE] = nullable ? 1 : 0;
        group[SEQUENCE] = saturatedAdd(group[SEQUENCE], cost);
        group[LAST_COST] = cost;
        group[LAST_QUANTIFIABLE] = quantifiable ? 1 : 0;
        group[LAST_HOLDS_QUANTIFIER] = holdsQuantifier ? 1 : 0;
        if (holdsQuantifier) {
            group[HOLDS_QUANTIFIER] = 1;
        }
    }

    /** @return the index after the allowed escape at {@code index}, or -1 when it is not allowed */
    static int escapeEnd(String regex, int index, boolean inClass) {
        if (index + 1 >= regex.length()) {
            return -1;
        }
        char escaped = regex.charAt(index + 1);
        if (!Character.isLetterOrDigit(escaped)) {
            return index + 2;
        }
        if ("dDwWsStnrfe".indexOf(escaped) >= 0 || (!inClass && "bBAzZ".indexOf(escaped) >= 0)) {
            return index + 2;
        }
        if (escaped == 'u' || escaped == 'x') {
            int digits = escaped == 'u' ? 4 : 2;
            int end = index + 2 + digits;
            return end <= regex.length() && regex.substring(index + 2, end).chars().allMatch(ch -> Character.digit(ch, 16) >= 0) ? end : -1;
        }
        if (escaped == 'p' || escaped == 'P') {
            if (index + 2 < regex.length() && Character.isLetter(regex.charAt(index + 2))) {
                return index + 3;
            }
            int close = closingBrace(regex, index + 2);
            if (index + 2 < regex.length() && regex.charAt(index + 2) == '{' && close > index + 3
                && regex.substring(index + 3, close).chars().allMatch(ch -> Character.isLetterOrDigit(ch) || ch == '_' || ch == '=')) {
                return close + 1;
            }
        }
        return -1;
    }

    /** @return the index after the allowed character class at {@code index}, or -1 when it is not allowed */
    static int classEnd(String regex, int index) {
        int position = index + 1;
        if (position < regex.length() && regex.charAt(position) == '^') {
            position++;
        }
        if (position < regex.length() && regex.charAt(position) == ']') {
            position++;
        }
        while (position < regex.length()) {
            char character = regex.charAt(position);
            if (character == ']') {
                return position + 1;
            } else if (character == '[' || (character == '&' && position + 1 < regex.length() && regex.charAt(position + 1) == '&')) {
                return -1;
            } else if (character == '\\') {
                position = escapeEnd(regex, position, true);
                if (position < 0) {
                    return -1;
                }
            } else {
                position++;
            }
        }
        return -1;
    }

    /** @return the <code>}</code> at most 40 characters after the <code>{</code> at {@code index}, or -1 */
    static int closingBrace(String regex, int index) {
        int end = Math.min(regex.length(), index + 2 + MAX_REPEAT_BOUNDS_LENGTH);
        for (int position = index + 1; position < end; position++) {
            if (regex.charAt(position) == '}') {
                return position;
            }
        }
        return -1;
    }

    /** @return the larger bound of {@code n}, {@code n,} or {@code n,m}, or -1 when it is not a counted repeat */
    private static long repeatBound(String bounds) {
        int comma = bounds.indexOf(',');
        String lower = comma < 0 ? bounds : bounds.substring(0, comma);
        String upper = comma < 0 || bounds.substring(comma + 1).isEmpty() ? lower : bounds.substring(comma + 1);
        if (lower.isEmpty() || !lower.chars().allMatch(Character::isDigit) || !upper.chars().allMatch(Character::isDigit)) {
            return -1;
        }
        return upper.length() > 18 ? Long.MAX_VALUE : Long.parseLong(upper);
    }

    static long saturatedAdd(long left, long right) {
        long sum = left + right;
        return sum < 0 ? Long.MAX_VALUE : sum;
    }

    static long saturatedMultiply(long left, long right) {
        return left != 0 && right > Long.MAX_VALUE / left ? Long.MAX_VALUE : left * right;
    }

    private static final class ReadsExceeded extends RuntimeException {
        ReadsExceeded() {
            super(null, null, false, false);
        }
    }

    /** {@code text} read through a count: the regex engine reads every character through charAt, each charged the pattern's cost */
    private static final class CountedSequence implements CharSequence {
        private final String text;
        private final long limit;
        private final long perRead;
        private final long[] used;

        private CountedSequence(String text, long limit, long perRead, long[] used) {
            this.text = text;
            this.limit = limit;
            this.perRead = perRead;
            this.used = used;
        }

        @Override
        public char charAt(int index) {
            used[0] = saturatedAdd(used[0], perRead);
            if (used[0] > limit) {
                throw new ReadsExceeded();
            }
            return text.charAt(index);
        }

        @Override
        public int length() {
            return text.length();
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new CountedSequence(text.substring(start, end), limit, perRead, used);
        }

        @Override
        public String toString() {
            return text;
        }
    }
}
