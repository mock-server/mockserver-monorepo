package org.mockserver.openapi.examples;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fits a value of a schema's {@code pattern} to its {@code minLength} and {@code maxLength} when padding or cutting
 * it would break the pattern, as for a decimal {@code ^-?\d+(\.\d+)?$} or a slug {@code ^[a-z0-9]+(-[a-z0-9]+)*$},
 * whose nested quantifiers {@link BoundedPattern} does not run. The pattern is compiled to a Thompson automaton,
 * and a string of an allowed length is walked out of it in time linear in that length, keeping the value's own
 * character wherever the automaton allows it. java.util.regex then checks the result within the run's
 * {@link BoundedPattern.Reads}, so this class only proposes a value: a mistake in it can lose a fit, never return
 * a value the pattern does not find.
 */
final class PatternLengthFit {

    /** the most automaton states a pattern may compile to, counted repeats included */
    static final int MAX_STATES = 4096;
    /** the most lengths tried, from the bound that was broken towards the other one */
    static final int MAX_LENGTHS_TRIED = 8;
    private static final int MAX_GROUP_DEPTH = 64;
    private static final int MAX_REPEAT = 100_000;
    private static final int MAX_CACHED_PATTERNS = 512;
    /** the most automaton states the pattern cache holds, at most 29 bytes of arrays each, so about 7.6 MB */
    static final long MAX_CACHED_STATES = 1L << 18;
    private static final int MAX_CACHED_CLASSES = 512;
    /** the most source characters each cache holds, which bounds its java.util.regex {@code Pattern}s */
    static final long MAX_CACHED_CHARACTERS = 1L << 17;
    // characters tried, in order, for a class the value's own character is not in
    private static final String REPRESENTATIVES = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ-_.";
    // REPRESENTATIVES then the rest of U+0020 to U+02FF, searched once per class for its first member
    private static final String SCAN = scanOrder();
    private static final Pattern NEVER = Pattern.compile("(?!)");
    private static final int ANY = -1;
    private static final byte CHARACTER = 0;
    private static final byte SPLIT = 1;
    private static final byte START = 2;
    private static final byte END = 3;
    private static final byte ACCEPT = 4;
    private static final Map<String, Cached> COMPILED = new ConcurrentHashMap<>();
    // one compiled class per distinct class source, shared by every pattern that has it
    private static final Map<String, ClassMembers> CLASSES = new ConcurrentHashMap<>();
    // guarded by COMPILED
    private static long cachedStates;
    // guarded by COMPILED
    private static long cachedPatternCharacters;
    // guarded by CLASSES
    private static long cachedClassCharacters;
    // for tests only, per thread so no other thread's work is counted: classes compiled, class evaluations in
    // walks, patterns compiled, and patterns parsed
    private static final ThreadLocal<long[]> COUNTS = ThreadLocal.withInitial(() -> new long[4]);

    private PatternLengthFit() {
    }

    /**
     * @param value         the value that breaks {@code minLength} or {@code maxLength}
     * @param like          the string whose characters the result keeps where the pattern allows them, such as
     *                      {@code value} padded or cut to length, or rebuilt for its format
     * @param maxCharacters the most code points the result may have, from the run's character budget
     * @return a string of {@code minLength} to {@code maxLength} code points, made like {@code like}, that
     * java.util.regex confirms {@code pattern} finds and that is not an invalid {@code format}; or {@code null}
     * when {@code value} already fits, the pattern is outside the supported subset, no string of an allowed length
     * can be made within the reads left, or the check of the result does not confirm it
     */
    static String fit(String pattern, String value, String like, String format, Integer minLength, Integer maxLength, long maxCharacters, BoundedPattern.Reads reads) {
        if (value == null || like == null || pattern == null) {
            return null;
        }
        int length = value.codePointCount(0, value.length());
        boolean tooShort = minLength != null && length < minLength;
        boolean tooLong = maxLength != null && length > maxLength;
        if (!tooShort && !tooLong || (minLength != null && maxLength != null && minLength > maxLength)) {
            return null;
        }
        long limit = Math.min(reads.left(), BoundedPattern.READS_PER_CHECK);
        // the setup alone charges more than the pattern's length, so this refuses, before compiling anything, only
        // what the charge below would refuse; with no reads left nothing is compiled
        if (pattern.length() >= limit) {
            return null;
        }
        long lowest = minLength != null ? minLength : 0;
        long highest = Math.min(maxLength != null ? maxLength : Long.MAX_VALUE, maxCharacters);
        int step = tooShort ? 1 : -1;
        long target = tooShort ? minLength : maxLength;
        if (target < lowest || target > highest) {
            return null;
        }
        Automaton automaton = compile(pattern, target + 1, limit);
        if (automaton == null) {
            return null;
        }
        int[] preferred = like.codePoints().toArray();
        long spent = 0;
        ClassMembers[] classes = null;
        for (int tried = 0; tried < MAX_LENGTHS_TRIED && target >= lowest && target <= highest; tried++, target += step) {
            long work = BoundedPattern.saturatedMultiply(target + 1, automaton.workPerPosition());
            if (classes == null) {
                // the first length also pays for the setup, so a fit refused up front spends and compiles nothing
                work = BoundedPattern.saturatedAdd(work, automaton.setupWork());
            }
            if (BoundedPattern.saturatedAdd(spent, work) > limit) {
                return null;
            }
            spent += work;
            reads.spend(work);
            if (classes == null) {
                classes = automaton.resolveClasses();
            }
            String candidate = automaton.walk((int) target, preferred, classes);
            if (candidate != null) {
                return confirmed(automaton, candidate, format, reads) ? candidate : null;
            }
        }
        return null;
    }

    /** @return whether {@code candidate} is a valid {@code format} and java.util.regex finds the automaton's pattern in it */
    static boolean confirmed(Automaton automaton, String candidate, String format, BoundedPattern.Reads reads) {
        if (Boolean.FALSE.equals(ExampleConstraints.satisfiesFormat(format, candidate))) {
            return false;
        }
        // as BoundedPattern.find charges, so a check it would refuse up front spends nothing
        long perRead = automaton.cost;
        if (BoundedPattern.saturatedMultiply(perRead, candidate.length() + 1L) > Math.min(reads.left(), BoundedPattern.READS_PER_CHECK)) {
            return false;
        }
        return Boolean.TRUE.equals(BoundedPattern.find(new BoundedPattern.Compiled(automaton.pattern, perRead), candidate, reads));
    }

    /** @return {@code regex} compiled, from a cache, or {@code null} when it is outside the supported subset */
    static Automaton compile(String regex) {
        return compile(regex, 0, Long.MAX_VALUE);
    }

    /**
     * @return {@code regex} compiled, from a cache, or {@code null} when it is outside the supported subset or when,
     * not yet compiled, its setup and {@code positions} positions of the walk, worked out from the parse, would be
     * charged more than {@code limit}
     */
    private static Automaton compile(String regex, long positions, long limit) {
        if (regex.length() > BoundedPattern.MAX_PATTERN_LENGTH) {
            return null;
        }
        Cached cached = COMPILED.get(regex);
        if (cached != null && cached.parsedOnly() && charge(positions, cached.perPosition(), cached.setupWork()) > limit) {
            return null;
        }
        if (cached == null || cached.parsedOnly()) {
            try {
                // parsed first, so a pattern over the subset's size or the reads left is refused before
                // java.util.regex compiles it; a refused pattern keeps its charges, so it is not parsed again
                COUNTS.get()[3]++;
                Parser parser = new Parser(regex);
                Node root = parser.parse();
                String[] classSources = parser.classSources.toArray(new String[0]);
                long[] built = Automaton.built(root);
                long perPosition = Automaton.workPerPosition(built[0] + Automaton.FRAME_STATES, built[1] + Automaton.FRAME_MOVES, Automaton.classWork(classSources));
                long setupWork = Automaton.setupWork(regex.length(), perPosition, classSources);
                if (charge(positions, perPosition, setupWork) > limit) {
                    cached = new Cached(null, perPosition, setupWork);
                } else {
                    Pattern pattern = Pattern.compile(regex);
                    cached = new Cached(new Automaton(pattern, root, parser.atoms.stream().mapToInt(Integer::intValue).toArray(), classSources), perPosition, setupWork);
                    COUNTS.get()[2]++;
                }
            } catch (RuntimeException | StackOverflowError unsupported) {
                cached = Cached.UNSUPPORTED;
            }
            cache(regex, cached);
        }
        return cached.automaton();
    }

    private static long charge(long positions, long perPosition, long setupWork) {
        return BoundedPattern.saturatedAdd(BoundedPattern.saturatedMultiply(positions, perPosition), setupWork);
    }

    /** a compiled pattern only replaces one that is parsed only, so a pattern never goes back to being parsed only */
    private static void cache(String regex, Cached cached) {
        long states = cached.automaton() == null ? 0 : cached.automaton().kind.length;
        synchronized (COMPILED) {
            Cached previous = COMPILED.get(regex);
            if (previous != null && !previous.parsedOnly()) {
                return;
            }
            // only an entry holding a Pattern counts its characters, so refused patterns clear the compiled ones
            // only through the 512-entry bound, never by their length; an upgraded entry counts them when compiled
            long characters = cached.automaton() != null ? regex.length() : 0;
            if ((previous == null && COMPILED.size() >= MAX_CACHED_PATTERNS) || cachedStates + states > MAX_CACHED_STATES || cachedPatternCharacters + characters > MAX_CACHED_CHARACTERS) {
                COMPILED.clear();
                cachedStates = 0;
                cachedPatternCharacters = 0;
            }
            COMPILED.put(regex, cached);
            cachedStates += states;
            cachedPatternCharacters += characters;
        }
    }

    /**
     * a pattern's entry in the pattern cache: its automaton; or, for a pattern parsed only, because no fit could yet
     * pay to compile it, the charges worked out from the parse; or neither, for a pattern outside the subset
     */
    private record Cached(Automaton automaton, long perPosition, long setupWork) {
        static final Cached UNSUPPORTED = new Cached(null, -1, -1);

        boolean parsedOnly() {
            return automaton == null && perPosition >= 0;
        }
    }

    /** @return whether {@code regex} is in the pattern cache compiled, or as outside the subset, not parsed only */
    static boolean patternCached(String regex) {
        Cached cached = COMPILED.get(regex);
        return cached != null && !cached.parsedOnly();
    }

    /** @return the automaton states the pattern cache holds */
    static long cachedStates() {
        synchronized (COMPILED) {
            return cachedStates;
        }
    }

    /** @return the source characters of the compiled patterns the pattern cache holds */
    static long cachedPatternCharacters() {
        synchronized (COMPILED) {
            return cachedPatternCharacters;
        }
    }

    /** for tests: @return whether the pattern cache's state and character totals are those of the entries it holds */
    static boolean cacheTotalsMatchEntries() {
        synchronized (COMPILED) {
            long states = 0;
            long characters = 0;
            for (Map.Entry<String, Cached> entry : COMPILED.entrySet()) {
                Automaton automaton = entry.getValue().automaton();
                if (automaton != null) {
                    states += automaton.kind.length;
                    characters += entry.getKey().length();
                }
            }
            return states == cachedStates && characters == cachedPatternCharacters;
        }
    }

    /** @return the source characters of the classes the class cache holds */
    static long cachedClassCharacters() {
        synchronized (CLASSES) {
            return cachedClassCharacters;
        }
    }

    /** for tests: @return how many classes this thread has compiled into the class cache */
    static long classesCompiled() {
        return COUNTS.get()[0];
    }

    /** for tests: @return how many times this thread's walks have matched a code point against a class */
    static long classEvaluations() {
        return COUNTS.get()[1];
    }

    /** for tests: @return how many patterns this thread has compiled with java.util.regex into automata */
    static long patternsCompiled() {
        return COUNTS.get()[2];
    }

    /** for tests: @return how many patterns this thread has parsed, whether or not they were then compiled */
    static long patternsParsed() {
        return COUNTS.get()[3];
    }

    private static final class Unsupported extends RuntimeException {
        Unsupported() {
            super(null, null, false, false);
        }
    }

    /** @return whether the class {@code source} is compiled in the shared cache */
    static boolean classCached(String source) {
        return CLASSES.containsKey(source);
    }

    private static String scanOrder() {
        StringBuilder order = new StringBuilder(REPRESENTATIVES);
        for (char character = 0x20; character < 0x300; character++) {
            if (REPRESENTATIVES.indexOf(character) < 0) {
                order.append(character);
            }
        }
        return order.toString();
    }

    /** a character class java.util.regex matches a code point against, and the first of {@link #SCAN} in it, or -1 */
    private record ClassMembers(Pattern javaClass, int representative) {

        /**
         * a bound on the work of matching one code point against {@code source}: java.util.regex tests a class
         * item by item, and each item takes at least one character of the source
         */
        static long evaluationWork(String source) {
            return source.length();
        }

        /** a bound on the work of compiling {@code source} and matching each character of {@link #SCAN} against it */
        static long work(String source) {
            return BoundedPattern.saturatedAdd(source.length(), BoundedPattern.saturatedMultiply(SCAN.length(), evaluationWork(source)));
        }

        static ClassMembers of(String source) {
            ClassMembers members = CLASSES.get(source);
            if (members == null) {
                try {
                    Matcher first = Pattern.compile(source).matcher(SCAN);
                    members = new ClassMembers(first.pattern(), first.find() ? first.group().codePointAt(0) : -1);
                } catch (RuntimeException | StackOverflowError unsupported) {
                    members = new ClassMembers(NEVER, -1);
                }
                synchronized (CLASSES) {
                    if (CLASSES.size() >= MAX_CACHED_CLASSES || cachedClassCharacters + source.length() > MAX_CACHED_CHARACTERS) {
                        CLASSES.clear();
                        cachedClassCharacters = 0;
                    }
                    if (CLASSES.putIfAbsent(source, members) == null) {
                        cachedClassCharacters += source.length();
                    }
                }
                COUNTS.get()[0]++;
            }
            return members;
        }
    }

    /** matches one walk's code points against an automaton's classes, each class at most once per position */
    private static final class Membership {
        private final ClassMembers[] classes;
        private final Matcher[] matchers;
        private final int[] checkedAt;
        private final boolean[] member;
        private long evaluations;

        Membership(ClassMembers[] classes) {
            this.classes = classes;
            matchers = new Matcher[classes.length];
            checkedAt = new int[classes.length];
            member = new boolean[classes.length];
            Arrays.fill(checkedAt, -1);
        }

        /** {@code text} is {@code codePoint} as a string, and both are the same for every call at one {@code position} */
        boolean contains(int classIndex, int codePoint, String text, int position) {
            if (checkedAt[classIndex] != position) {
                checkedAt[classIndex] = position;
                ClassMembers members = classes[classIndex];
                if (codePoint == members.representative()) {
                    member[classIndex] = true;
                } else {
                    Matcher matcher = matchers[classIndex];
                    matchers[classIndex] = matcher = matcher == null ? members.javaClass().matcher(text) : matcher.reset(text);
                    member[classIndex] = matcher.matches();
                    evaluations++;
                }
            }
            return member[classIndex];
        }
    }

    private sealed interface Node permits Atom, Anchor, Sequence, Choice, Repeat {
        boolean nullable();

        /** an upper bound on the states the node compiles to */
        long size();
    }

    private record Atom(int index) implements Node {
        public boolean nullable() {
            return false;
        }

        public long size() {
            return 1;
        }
    }

    private record Anchor(boolean start) implements Node {
        public boolean nullable() {
            return true;
        }

        public long size() {
            return 1;
        }
    }

    private record Sequence(List<Node> nodes, boolean nullable, long size) implements Node {
    }

    private record Choice(List<Node> alternatives, long size) implements Node {
        public boolean nullable() {
            return false;
        }
    }

    private record Repeat(Node node, int min, int max, boolean nullable, long size) implements Node {
    }

    /**
     * A recursive-descent parser for: literals; escaped punctuation; {@code \d \D \w \W \s \S \t \n \r \f \e},
     * {@code \p{..}} and {@code u}/{@code x} hex escapes; the anchors {@code ^ $ \A \z \Z}; {@code .}; character
     * classes with no nested {@code [}, {@code &&}, {@code \Q} or {@code \c}; groups {@code (} and {@code (?:},
     * nested to any depth up to 64; alternation; and greedy or lazy quantifiers, nested to any depth. It refuses,
     * as {@link BoundedPattern} does, the choices that can succeed without reading, so the check of a result
     * cannot backtrack without a read to charge: an alternative that can match empty, and a repeat whose count
     * can vary over something that can match empty.
     */
    private static final class Parser {
        private final String regex;
        // per atom: a literal code point, or -1 - the index of its class in classSources
        private final List<Integer> atoms = new ArrayList<>();
        private final List<String> classSources = new ArrayList<>();
        private final Map<String, Integer> classIndex = new HashMap<>();
        private int position;
        private int depth;

        Parser(String regex) {
            this.regex = regex;
        }

        Node parse() {
            Node node = alternation();
            if (position < regex.length()) {
                throw new Unsupported();
            }
            return node;
        }

        private Node alternation() {
            List<Node> alternatives = new ArrayList<>();
            alternatives.add(sequence());
            while (position < regex.length() && regex.charAt(position) == '|') {
                position++;
                alternatives.add(sequence());
            }
            if (alternatives.size() == 1) {
                return alternatives.get(0);
            }
            long size = alternatives.size() - 1L;
            for (Node alternative : alternatives) {
                if (alternative.nullable()) {
                    throw new Unsupported();
                }
                size = checked(BoundedPattern.saturatedAdd(size, alternative.size()));
            }
            return new Choice(alternatives, size);
        }

        private Node sequence() {
            List<Node> nodes = new ArrayList<>();
            boolean nullable = true;
            long size = 0;
            while (position < regex.length() && regex.charAt(position) != '|' && regex.charAt(position) != ')') {
                Node node = quantified(atom());
                nodes.add(node);
                nullable &= node.nullable();
                size = checked(BoundedPattern.saturatedAdd(size, node.size()));
            }
            return new Sequence(nodes, nullable, size);
        }

        private Node atom() {
            char character = regex.charAt(position);
            switch (character) {
                case '(' -> {
                    if (regex.startsWith("(?", position)) {
                        if (!regex.startsWith("(?:", position)) {
                            throw new Unsupported();
                        }
                        position += 3;
                    } else {
                        position++;
                    }
                    if (++depth > MAX_GROUP_DEPTH) {
                        throw new Unsupported();
                    }
                    Node group = alternation();
                    if (position >= regex.length() || regex.charAt(position) != ')') {
                        throw new Unsupported();
                    }
                    position++;
                    depth--;
                    return group;
                }
                case '[' -> {
                    int end = BoundedPattern.classEnd(regex, position);
                    if (end < 0) {
                        throw new Unsupported();
                    }
                    return javaClass(position, end);
                }
                case '\\' -> {
                    return escape();
                }
                case '.' -> {
                    return javaClass(position, position + 1);
                }
                case '^', '$' -> {
                    position++;
                    return new Anchor(character == '^');
                }
                case '*', '+', '?', '{' -> throw new Unsupported();
                default -> {
                    int codePoint = regex.codePointAt(position);
                    position += Character.charCount(codePoint);
                    return literal(codePoint);
                }
            }
        }

        private Node escape() {
            int end = BoundedPattern.escapeEnd(regex, position, false);
            if (end < 0) {
                throw new Unsupported();
            }
            char escaped = regex.charAt(position + 1);
            int start = position;
            position = end;
            return switch (escaped) {
                case 'A' -> new Anchor(true);
                case 'z', 'Z' -> new Anchor(false);
                case 'd', 'D', 'w', 'W', 's', 'S', 'p', 'P' -> javaClass(start, end);
                case 't' -> literal('\t');
                case 'n' -> literal('\n');
                case 'r' -> literal('\r');
                case 'f' -> literal('\f');
                case 'e' -> literal('\u001B');
                case 'u', 'x' -> {
                    int codePoint = Integer.parseInt(regex.substring(start + 2, end), 16);
                    if (Character.isSurrogate((char) codePoint)) {
                        throw new Unsupported();
                    }
                    yield literal(codePoint);
                }
                default -> {
                    // \b and \B need word-boundary rules, and a lone surrogate escape splits a code point
                    if (Character.isLetterOrDigit(escaped) || Character.isSurrogate(escaped)) {
                        throw new Unsupported();
                    }
                    yield literal(escaped);
                }
            };
        }

        private Node quantified(Node node) {
            if (position >= regex.length()) {
                return node;
            }
            char character = regex.charAt(position);
            int min;
            int max;
            switch (character) {
                case '*' -> {
                    min = 0;
                    max = -1;
                    position++;
                }
                case '+' -> {
                    min = 1;
                    max = -1;
                    position++;
                }
                case '?' -> {
                    min = 0;
                    max = 1;
                    position++;
                }
                case '{' -> {
                    int close = BoundedPattern.closingBrace(regex, position);
                    if (close < 0) {
                        throw new Unsupported();
                    }
                    String bounds = regex.substring(position + 1, close);
                    int comma = bounds.indexOf(',');
                    min = count(comma < 0 ? bounds : bounds.substring(0, comma));
                    max = comma < 0 ? min : comma == bounds.length() - 1 ? -1 : count(bounds.substring(comma + 1));
                    if (max >= 0 && max < min) {
                        throw new Unsupported();
                    }
                    position = close + 1;
                }
                default -> {
                    return node;
                }
            }
            if (position < regex.length() && regex.charAt(position) == '?') {
                // lazy: the same strings are found, only in another order
                position++;
            }
            if (position < regex.length() && "*+?{".indexOf(regex.charAt(position)) >= 0) {
                // a possessive quantifier changes the strings found, and a second quantifier is not in the subset
                throw new Unsupported();
            }
            if (node instanceof Anchor || (node.nullable() && min != max)) {
                throw new Unsupported();
            }
            long copies = max < 0 ? min + 1L : max;
            long splits = max < 0 ? 1 : max - min;
            long size = checked(BoundedPattern.saturatedAdd(BoundedPattern.saturatedMultiply(Math.max(1, node.size()), copies), splits));
            return new Repeat(node, min, max, min == 0 || node.nullable(), size);
        }

        private static int count(String digits) {
            if (digits.isEmpty() || digits.length() > 6 || !digits.chars().allMatch(Character::isDigit)) {
                throw new Unsupported();
            }
            int count = Integer.parseInt(digits);
            if (count > MAX_REPEAT) {
                throw new Unsupported();
            }
            return count;
        }

        private Node literal(int codePoint) {
            atoms.add(codePoint);
            return new Atom(atoms.size() - 1);
        }

        /** a class is only named here; it is compiled when a fit that has paid for it runs */
        private Node javaClass(int start, int end) {
            position = end;
            String source = regex.substring(start, end);
            Integer index = classIndex.get(source);
            if (index == null) {
                index = classSources.size();
                classSources.add(source);
                classIndex.put(source, index);
            }
            atoms.add(-1 - index);
            return new Atom(atoms.size() - 1);
        }

        private static long checked(long size) {
            if (size > MAX_STATES) {
                throw new Unsupported();
            }
            return size;
        }
    }

    /**
     * The automaton of {@code .*?(pattern).*}, the strings JSON Schema's unanchored pattern finds: each state reads
     * one character, splits two ways, asserts it is at the start or end, or accepts.
     */
    static final class Automaton {
        // the accept state, and a split and a reader each for the leading and the trailing .*
        static final int FRAME_STATES = 5;
        // the two moves of each of the frame's two splits
        static final int FRAME_MOVES = 4;
        private final Pattern pattern;
        private final int[] atoms;
        private final String[] classSources;
        private final byte[] kind;
        private final int[] atom;
        private final int[] out1;
        private final int[] out2;
        // the states that move to each state without reading, as offsets into epsilonFrom
        private final int[] epsilonStart;
        private final int[] epsilonFrom;
        private final int start;
        private final int accept;
        // the steps java.util.regex can take between two reads, as BoundedPattern.repetitionCost estimates them
        private final long cost;
        private final long setupWork;
        private final long perPosition;

        private Automaton(Pattern pattern, Node root, int[] atoms, String[] classSources) {
            this.pattern = pattern;
            this.atoms = atoms;
            this.classSources = classSources;
            int capacity = (int) root.size() + FRAME_STATES;
            cost = capacity;
            kind = new byte[capacity];
            atom = new int[capacity];
            out1 = new int[capacity];
            out2 = new int[capacity];
            accept = add(ACCEPT, ANY, -1, -1);
            int suffix = add(SPLIT, ANY, accept, -1);
            out2[suffix] = add(CHARACTER, ANY, suffix, -1);
            int prefix = add(SPLIT, ANY, build(root, suffix), -1);
            out2[prefix] = add(CHARACTER, ANY, prefix, -1);
            start = prefix;
            int[] counts = new int[size + 1];
            for (int state = 0; state < size; state++) {
                if (kind[state] != CHARACTER && kind[state] != ACCEPT) {
                    counts[out1[state] + 1]++;
                    if (kind[state] == SPLIT) {
                        counts[out2[state] + 1]++;
                    }
                }
            }
            for (int state = 0; state < size; state++) {
                counts[state + 1] += counts[state];
            }
            epsilonStart = counts.clone();
            epsilonFrom = new int[counts[size]];
            for (int state = 0; state < size; state++) {
                if (kind[state] != CHARACTER && kind[state] != ACCEPT) {
                    epsilonFrom[counts[out1[state]]++] = state;
                    if (kind[state] == SPLIT) {
                        epsilonFrom[counts[out2[state]]++] = state;
                    }
                }
            }
            perPosition = workPerPosition(size, epsilonFrom.length, classWork(classSources));
            setupWork = setupWork(pattern.pattern().length(), perPosition, classSources);
        }

        private int size;

        /** the most work matching one code point against each of {@code classSources} takes */
        static long classWork(String[] classSources) {
            long evaluation = 0;
            for (String source : classSources) {
                evaluation = BoundedPattern.saturatedAdd(evaluation, ClassMembers.evaluationWork(source));
            }
            return evaluation;
        }

        /** see {@link #workPerPosition()}, for an automaton of {@code states} states and {@code moves} moves without reading */
        static long workPerPosition(long states, long moves, long classWork) {
            return BoundedPattern.saturatedAdd(2L * (states + moves) + 1, classWork);
        }

        /** see {@link #setupWork()} */
        static long setupWork(int patternLength, long perPosition, String[] classSources) {
            long setup = BoundedPattern.saturatedAdd(patternLength, perPosition);
            for (String source : classSources) {
                setup = BoundedPattern.saturatedAdd(setup, ClassMembers.work(source));
            }
            return setup;
        }

        /**
         * @return the states, and the moves without reading between them, that {@link #build} adds for {@code node}:
         * a split has two moves and an anchor one; {@link Node#size} bounds the states from above
         */
        static long[] built(Node node) {
            if (node instanceof Atom) {
                return new long[]{1, 0};
            } else if (node instanceof Anchor) {
                return new long[]{1, 1};
            }
            long[] total = new long[2];
            long splits = 0;
            if (node instanceof Sequence sequence) {
                for (Node child : sequence.nodes()) {
                    add(total, built(child), 1);
                }
            } else if (node instanceof Choice choice) {
                for (Node alternative : choice.alternatives()) {
                    add(total, built(alternative), 1);
                }
                splits = choice.alternatives().size() - 1L;
            } else {
                Repeat repeat = (Repeat) node;
                add(total, built(repeat.node()), repeat.max() < 0 ? repeat.min() + 1L : repeat.max());
                splits = repeat.max() < 0 ? 1 : repeat.max() - repeat.min();
            }
            add(total, new long[]{1, 2}, splits);
            return total;
        }

        private static void add(long[] total, long[] counts, long copies) {
            total[0] += counts[0] * copies;
            total[1] += counts[1] * copies;
        }

        /**
         * a bound on the work done once per fit: compiling the pattern and building this automaton, and compiling
         * each distinct class and finding its first member, counted whether or not they are cached
         */
        long setupWork() {
            return setupWork;
        }

        /** the most java.util.regex is charged per read when it confirms a value */
        long confirmationCostPerRead() {
            return cost;
        }

        /** @return each distinct class, compiled, from the shared cache, in the order of {@code classSources} */
        ClassMembers[] resolveClasses() {
            ClassMembers[] classes = new ClassMembers[classSources.length];
            for (int index = 0; index < classes.length; index++) {
                classes[index] = ClassMembers.of(classSources[index]);
            }
            return classes;
        }

        private int representative(int atomIndex, ClassMembers[] classes) {
            int code = atoms[atomIndex];
            return code >= 0 ? code : classes[-1 - code].representative();
        }

        private boolean contains(int atomIndex, int codePoint, String text, int position, Membership membership) {
            int code = atoms[atomIndex];
            return code >= 0 ? code == codePoint : membership.contains(-1 - code, codePoint, text, position);
        }

        /**
         * a bound on the steps one position of {@link #walk} takes: the backward and the forward pass over every
         * state and move, and matching the preferred code point against each distinct class once
         */
        long workPerPosition() {
            return perPosition;
        }

        private int add(byte stateKind, int stateAtom, int next, int alternative) {
            kind[size] = stateKind;
            atom[size] = stateAtom;
            out1[size] = next;
            out2[size] = alternative;
            return size++;
        }

        /** @return the entry state of {@code node}, whose exit is {@code next}; built backwards, so no state is patched */
        private int build(Node node, int next) {
            if (node instanceof Atom character) {
                return add(CHARACTER, character.index(), next, -1);
            } else if (node instanceof Anchor anchor) {
                return add(anchor.start() ? START : END, ANY, next, -1);
            } else if (node instanceof Sequence sequence) {
                int entry = next;
                for (int index = sequence.nodes().size() - 1; index >= 0; index--) {
                    entry = build(sequence.nodes().get(index), entry);
                }
                return entry;
            } else if (node instanceof Choice choice) {
                List<Node> alternatives = choice.alternatives();
                int entry = build(alternatives.get(alternatives.size() - 1), next);
                for (int index = alternatives.size() - 2; index >= 0; index--) {
                    entry = add(SPLIT, ANY, build(alternatives.get(index), next), entry);
                }
                return entry;
            }
            Repeat repeat = (Repeat) node;
            int entry;
            if (repeat.max() < 0) {
                entry = add(SPLIT, ANY, -1, next);
                out1[entry] = build(repeat.node(), entry);
            } else {
                entry = next;
                for (int optional = repeat.min(); optional < repeat.max(); optional++) {
                    entry = add(SPLIT, ANY, build(repeat.node(), entry), next);
                }
            }
            for (int required = 0; required < repeat.min(); required++) {
                entry = build(repeat.node(), entry);
            }
            return entry;
        }

        private boolean holds(int state, int position, int length) {
            return kind[state] == SPLIT || (kind[state] == START ? position == 0 : position == length);
        }

        /**
         * @return a string of exactly {@code length} code points the automaton accepts, taking at each position the
         * first move, in the pattern's own order of preference, that reads {@code preferred}'s code point there and
         * can still finish, else the first that can finish; {@code null} when no such string exists
         */
        String walk(int length, int[] preferred, ClassMembers[] classes) {
            BitSet[] canFinish = new BitSet[length + 1];
            BitSet seeds = new BitSet(size);
            seeds.set(accept);
            canFinish[length] = closeBackwards(seeds, length, length);
            for (int position = length - 1; position >= 0; position--) {
                seeds = new BitSet(size);
                for (int state = 0; state < size; state++) {
                    if (kind[state] == CHARACTER && canFinish[position + 1].get(out1[state]) && (atom[state] == ANY || representative(atom[state], classes) >= 0)) {
                        seeds.set(state);
                    }
                }
                canFinish[position] = closeBackwards(seeds, position, length);
                if (canFinish[position].isEmpty()) {
                    return null;
                }
            }
            if (!canFinish[0].get(start)) {
                return null;
            }
            StringBuilder walked = new StringBuilder(length);
            int state = start;
            int[] reading = new int[size];
            Membership membership = new Membership(classes);
            boolean complete = true;
            for (int position = 0; position < length && complete; position++) {
                int readers = readersFrom(state, position, length, reading);
                int want = position < preferred.length ? preferred[position] : -1;
                String text = want >= 0 ? new String(Character.toChars(want)) : null;
                int chosen = -1;
                int codePoint = -1;
                for (int index = 0; index < readers && chosen < 0 && want >= 0; index++) {
                    int reader = reading[index];
                    if (canFinish[position + 1].get(out1[reader]) && (atom[reader] == ANY || contains(atom[reader], want, text, position, membership))) {
                        chosen = reader;
                        codePoint = want;
                    }
                }
                for (int index = 0; index < readers && chosen < 0; index++) {
                    int reader = reading[index];
                    if (canFinish[position + 1].get(out1[reader])) {
                        int representative = atom[reader] == ANY ? 'a' : representative(atom[reader], classes);
                        if (representative >= 0) {
                            chosen = reader;
                            codePoint = representative;
                        }
                    }
                }
                if (chosen < 0) {
                    complete = false;
                } else {
                    walked.appendCodePoint(codePoint);
                    state = out1[chosen];
                }
            }
            COUNTS.get()[1] += membership.evaluations;
            return complete ? walked.toString() : null;
        }

        /** @return {@code seeds} and every state that reaches one at {@code position} without reading */
        private BitSet closeBackwards(BitSet seeds, int position, int length) {
            BitSet closed = (BitSet) seeds.clone();
            int[] pending = new int[size];
            int count = 0;
            for (int state = seeds.nextSetBit(0); state >= 0; state = seeds.nextSetBit(state + 1)) {
                pending[count++] = state;
            }
            while (count > 0) {
                int state = pending[--count];
                for (int index = epsilonStart[state]; index < epsilonStart[state + 1]; index++) {
                    int from = epsilonFrom[index];
                    if (!closed.get(from) && holds(from, position, length)) {
                        closed.set(from);
                        pending[count++] = from;
                    }
                }
            }
            return closed;
        }

        /**
         * Fills {@code reading} with the states that read a character, reached from {@code state} at
         * {@code position} without reading, in the pattern's order of preference.
         *
         * @return how many there are
         */
        private int readersFrom(int state, int position, int length, int[] reading) {
            BitSet visited = new BitSet(size);
            int[] pending = new int[2 * size + 1];
            int count = 0;
            int readers = 0;
            pending[count++] = state;
            while (count > 0) {
                int current = pending[--count];
                if (visited.get(current)) {
                    continue;
                }
                visited.set(current);
                if (kind[current] == CHARACTER) {
                    reading[readers++] = current;
                } else if (kind[current] != ACCEPT && holds(current, position, length)) {
                    if (kind[current] == SPLIT) {
                        pending[count++] = out2[current];
                    }
                    pending[count++] = out1[current];
                }
            }
            return readers;
        }
    }
}
