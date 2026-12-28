package org.mockserver.openapi.examples;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

public class PatternLengthFitTest {

    private static String fit(String pattern, String value, Integer minLength, Integer maxLength) {
        return PatternLengthFit.fit(pattern, value, value, null, minLength, maxLength, 1_000_000, BoundedPattern.Reads.forRun());
    }

    @Test
    public void shouldFitDecimalsAndSlugsToTheirLengthKeepingThePattern() {
        assertThat(fit("^-?\\d+(\\.\\d+)?$", "-12.5", 8, null), is("-12.5000"));
        assertThat(fit("^-?\\d+(\\.\\d+)?$", "-1234.5678", null, 4), is("-123"));
        assertThat(fit("^-?\\d+(\\.\\d+)?$", "-1234.5678", 2, 2), is("-1"));
        assertThat(fit("^[a-z0-9]+(-[a-z0-9]+)*$", "my-post-title", null, 9), is("my-post-t"));
        assertThat(fit("^[a-z0-9]+(-[a-z0-9]+)*$", "my-post", 12, null), is("my-postaaaaa"));
        // a cut that would end on the separator ends on a character the pattern allows there instead
        assertThat(fit("^[a-z0-9]+(-[a-z0-9]+)*$", "my-post-title", null, 8), is("my-posta"));
    }

    @Test
    public void shouldGiveValuesThePatternFindsAtEveryLengthTried() {
        for (String pattern : List.of("^-?\\d+(\\.\\d+)?$", "^[a-z0-9]+(-[a-z0-9]+)*$", "^(\\d{1,3}\\.){3}\\d{1,3}$", "^([a-z]+ ?){1,40}\\.$",
            "^[A-Z]{2}(\\d{2})?$", "[a-z]+(-[a-z]+)*", "^(?:[\\p{L}]+(?:'[\\p{L}]+)*)$", "^(a+)+$", "^\\w+(?:\\.\\w+)*@\\w+(?:\\.\\w+)+$")) {
            for (int length = 1; length <= 40; length++) {
                String fitted = fit(pattern, "a", length, length);
                if (fitted != null) {
                    assertThat(pattern, fitted.codePointCount(0, fitted.length()), is(length));
                    assertThat(pattern + " " + fitted, Pattern.compile(pattern).matcher(fitted).find(), is(true));
                }
            }
        }
        assertThat(fit("^(\\d{1,3}\\.){3}\\d{1,3}$", "1.2.3.4", 15, null), is("102.304.000.000"));
    }

    @Test
    public void shouldTryTheLengthsNextToABoundNoValueOfThePatternCanHave() {
        // no value of length 3, so the next allowed length is tried
        assertThat(fit("^[A-Z]{2}(\\d{2})?$", "AB", 3, null), is("AB00"));
        assertThat(fit("^\\d{3}$", "123", 5, null), nullValue());
        assertThat(fit("^\\d{3}$", "123", 5, 9), nullValue());
    }

    @Test
    public void shouldPlaceAnUnanchoredMatchAnywhereInTheValue() {
        assertThat(fit("[a-z]+(-[a-z]+)*", "AB", 5, null), is("ABaaa"));
        assertThat(fit("x(-y)+", "abc", null, 2), nullValue());
        assertThat(fit("(\\d+\\.)+\\d", "a", 4, null), is("a0.0"));
    }

    @Test
    public void shouldCountCodePointsNotChars() {
        assertThat(fit("^(?:😀|é)+$", "😀", 3, null), is("😀😀😀"));
    }

    @Test
    public void shouldGiveNothingForAValueThatAlreadyFitsOrForBoundsThatCannotBeMet() {
        assertThat(fit("^[a-z]+(-[a-z]+)*$", "ab-c", 2, 6), nullValue());
        assertThat(fit("^[a-z]+(-[a-z]+)*$", "ab-c", 7, 5), nullValue());
        assertThat(PatternLengthFit.fit("^[a-z]+(-[a-z]+)*$", "ab", "ab", null, 10, null, 9, BoundedPattern.Reads.forRun()), nullValue());
        // no length can be tried, so the pattern is not compiled
        long compiledBefore = PatternLengthFit.patternsCompiled();
        assertThat(PatternLengthFit.fit("^[a-z]+(-[a-z]+)*-unique-to-the-bounds-test$", "ab", "ab", null, 10, null, 9, BoundedPattern.Reads.forRun()), nullValue());
        assertThat(PatternLengthFit.patternsCompiled(), is(compiledBefore));
    }

    @Test
    public void shouldNotGiveAValueThatBreaksItsFormat() {
        assertThat(PatternLengthFit.fit("^[0-9]+(\\.[0-9]+)*$", "1.2.3.4", "1.2.3.4", "ipv4", 20, null, 1_000, BoundedPattern.Reads.forRun()), nullValue());
        assertThat(PatternLengthFit.fit("^[a-z]+(\\.[a-z]+)*@[a-z]+(\\.[a-z]+)+$", "ab@cd.ef", "ab@cd.ef", "email", 20, null, 1_000, BoundedPattern.Reads.forRun()), is("ab@cd.efaaaaaaaaaaaa"));
        // made like the value rebuilt for its format, the address keeps a short domain
        assertThat(PatternLengthFit.fit("^[a-z]+(\\.[a-z]+)*@[a-z]+(\\.[a-z]+)+$", "ab@cd.ef", ExampleConstraints.emailOfLength(20, "ab"), "email", 20, null, 1_000, BoundedPattern.Reads.forRun()), is("abaaaaaaaaaaaaa@a.co"));
    }

    @Test
    public void shouldRefusePatternsOutsideTheSubset() {
        for (String outside : List.of("^(?=a)a+$", "^(?!b)a+$", "(a)\\1", "(?<n>a)", "(?i)ab", "(?x)a b", "^a++$", "^a*+$", "a{2}{3}", "a**",
            "(a|)+", "(|a)", "(?:a?)+", "(a*)*", "(^)*", "^*", "\\ba\\b", "\\Ba", "\\Qa\\E", "\\R", "\\h", "[a[b]]", "[a&&b]", "\\c[", "\\0",
            "\\x{41}", "\\uD83D", "a{1000000}", "(?:(?:){1000}){998}z$", "(?:(?:(?:){1000}){1000}){1000}y", "(".repeat(65) + "a" + ")".repeat(65),
            "(unclosed", "a".repeat(BoundedPattern.MAX_PATTERN_LENGTH + 1))) {
            assertThat(outside, PatternLengthFit.compile(outside), nullValue());
            assertThat(outside, fit(outside, "a", 10, null), nullValue());
        }
        for (String inside : List.of("^-?\\d+(\\.\\d+)?$", "^[a-z0-9]+(-[a-z0-9]+)*$", "^([a-z]+ ?){1,40}\\.$", "(?:a(?:(?:){25}){27})*z$", "^(?:){3}$",
            "^[]a]$", "^a*?b+?c??$", "\\Aab\\z", "ab\\Z", "^[\\p{L} .'-]+$", "^\\u00e9\\x41?$", "^\\t\\n\\r\\f\\e\\.\\-$", "a{0}b", "^(a|b)+$", "^]}$")) {
            assertThat(inside, PatternLengthFit.compile(inside), notNullValue());
        }
    }

    @Test(timeout = 10_000)
    public void shouldSpendNothingWhenAFitWouldCostMoreThanOneCheck() {
        BoundedPattern.Reads reads = BoundedPattern.Reads.forRun();
        // a few hundred states at each of 5,001 positions is over one check, so nothing is generated
        assertThat(PatternLengthFit.fit("^([a-z]+ ?){1,40}\\.$", "ab.", "ab.", null, 5000, null, 1_000_000, reads), nullValue());
        assertThat(reads.left(), is(BoundedPattern.READS_PER_RUN));
        assertThat(PatternLengthFit.fit("(?:(?:){1000}){998}z$", "z", "z", null, 2000, null, 1_000_000, reads), nullValue());
        assertThat(reads.left(), is(BoundedPattern.READS_PER_RUN));
    }

    @Test
    public void shouldChargeAFitAndItsCheckToTheRunsReads() {
        BoundedPattern.Reads reads = BoundedPattern.Reads.forRun();
        assertThat(PatternLengthFit.fit("^-?\\d+(\\.\\d+)?$", "-12.5", "-12.5", null, 8, null, 1_000_000, reads), is("-12.5000"));
        assertThat(reads.left(), allOf(lessThan(BoundedPattern.READS_PER_RUN), greaterThan(BoundedPattern.READS_PER_RUN - BoundedPattern.READS_PER_CHECK)));
        BoundedPattern.Reads importTotal = new BoundedPattern.Reads(500, null);
        // the import has too few reads left for the fit, so it is not tried
        assertThat(PatternLengthFit.fit("^-?\\d+(\\.\\d+)?$", "-12.5", "-12.5", null, 8, null, 1_000_000, new BoundedPattern.Reads(BoundedPattern.READS_PER_RUN, importTotal)), nullValue());
        assertThat(importTotal.left(), is(500L));
    }

    @Test
    public void shouldNotCompileClassesForAFitItCannotPayFor() {
        // 300 distinct classes, none with a member in U+0020 to U+02FF, unique to this test
        StringBuilder regex = new StringBuilder("^");
        List<String> classes = new ArrayList<>();
        for (int index = 0; index < 300; index++) {
            String source = "[" + (char) (0x5000 + index) + "]";
            classes.add(source);
            regex.append(source);
        }
        String pattern = regex.append('$').toString();
        String value = "x".repeat(300);

        long compiledBefore = PatternLengthFit.classesCompiled();
        for (boolean cached : List.of(false, true)) {
            if (cached) {
                // so the fit's own charge refuses it, not the check before the pattern is compiled
                assertThat(PatternLengthFit.compile(pattern), notNullValue());
            }
            BoundedPattern.Reads none = new BoundedPattern.Reads(0, null);
            assertThat(PatternLengthFit.fit(pattern, value, value, null, null, 1, 1_000, none), nullValue());
            assertThat(none.left(), is(0L));
            BoundedPattern.Reads few = new BoundedPattern.Reads(1_000, null);
            assertThat(PatternLengthFit.fit(pattern, value, value, null, null, 1, 1_000, few), nullValue());
            assertThat(few.left(), is(1_000L));
            for (String source : classes) {
                assertThat(source, PatternLengthFit.classCached(source), is(false));
            }
            assertThat(PatternLengthFit.classesCompiled(), is(compiledBefore));
        }

        // with enough reads the classes are compiled, and charged before they are
        long setup = PatternLengthFit.compile(pattern).setupWork();
        assertThat(setup, greaterThan(300L * 700));
        BoundedPattern.Reads enough = BoundedPattern.Reads.forRun();
        assertThat(PatternLengthFit.fit(pattern, value, value, null, null, 1, 1_000, enough), nullValue());
        assertThat(enough.left(), lessThanOrEqualTo(BoundedPattern.READS_PER_RUN - setup));
        // counted on this thread, so a test on another thread that empties the shared class cache cannot change it
        assertThat(PatternLengthFit.classesCompiled(), is(compiledBefore + classes.size()));
    }

    @Test
    public void shouldNotCompileAPatternWithoutTheReadsToChargeItsSetup() {
        String pattern = "^[a-z]+(-[a-z]+)*-unique-to-the-no-reads-test$";
        for (long left : List.of(0L, (long) pattern.length())) {
            BoundedPattern.Reads reads = new BoundedPattern.Reads(left, null);
            assertThat(PatternLengthFit.fit(pattern, "ab", "ab", null, 60, null, 1_000, reads), nullValue());
            assertThat(reads.left(), is(left));
            assertThat(PatternLengthFit.patternCached(pattern), is(false));
        }
        assertThat(PatternLengthFit.compile(pattern), notNullValue());
    }

    @Test
    public void shouldNotCompileAPatternWhoseFirstLengthCostsMoreThanIsLeft() {
        for (String shape : List.of("(?:a?){2000}%sz", "\\A(?:){5}(?:[a-c]b*|\\d(?:x|yy)+){1,200}%s$")) {
            // two patterns of one shape and length are charged the same, and only the second is compiled below
            PatternLengthFit.Automaton same = PatternLengthFit.compile(String.format(shape, "first-length-test-1"));
            long charge = same.setupWork() + 41 * same.workPerPosition();
            assertThat(charge, lessThan(BoundedPattern.READS_PER_CHECK));
            String pattern = String.format(shape, "first-length-test-2");
            long compiledBefore = PatternLengthFit.patternsCompiled();

            BoundedPattern.Reads tooFew = new BoundedPattern.Reads(charge - 1, null);
            assertThat(PatternLengthFit.fit(pattern, "z", "z", null, 40, null, 1_000, tooFew), nullValue());
            assertThat(tooFew.left(), is(charge - 1));
            assertThat(PatternLengthFit.patternCached(pattern), is(false));
            assertThat(PatternLengthFit.patternsCompiled(), is(compiledBefore));

            // with the first length's charge left, the pattern is compiled and charged it
            BoundedPattern.Reads exact = new BoundedPattern.Reads(charge, null);
            assertThat(PatternLengthFit.fit(pattern, "z", "z", null, 40, null, 1_000, exact), nullValue());
            assertThat(exact.left(), is(0L));
            assertThat(PatternLengthFit.patternsCompiled(), is(compiledBefore + 1));
        }
    }

    @Test
    public void shouldParseARefusedPatternOnceAndCompileItOnceWhenAFitCanPay() {
        String pattern = "^[a-z]+(-[a-z]+)*-unique-to-the-parse-once-test$";
        long parsedBefore = PatternLengthFit.patternsParsed();
        long compiledBefore = PatternLengthFit.patternsCompiled();
        // more than the pattern's length, so it is parsed, but less than the first length's charge
        long left = pattern.length() + 1L;
        for (int refused = 0; refused < 100; refused++) {
            BoundedPattern.Reads reads = new BoundedPattern.Reads(left, null);
            assertThat(PatternLengthFit.fit(pattern, "ab", "ab", null, 60, null, 1_000, reads), nullValue());
            assertThat(reads.left(), is(left));
        }
        assertThat(PatternLengthFit.patternsParsed(), is(parsedBefore + 1));
        assertThat(PatternLengthFit.patternsCompiled(), is(compiledBefore));
        assertThat(PatternLengthFit.patternCached(pattern), is(false));

        // the first fit that can pay parses it once more and compiles it, and later fits use what it compiled
        for (int affordable = 0; affordable < 3; affordable++) {
            String fitted = PatternLengthFit.fit(pattern, "ab", "ab", null, 60, null, 1_000, BoundedPattern.Reads.forRun());
            assertThat(fitted, Pattern.compile(pattern).matcher(fitted).find(), is(true));
            assertThat(fitted.length(), is(60));
        }
        assertThat(PatternLengthFit.patternsParsed(), is(parsedBefore + 2));
        assertThat(PatternLengthFit.patternsCompiled(), is(compiledBefore + 1));
        assertThat(PatternLengthFit.patternCached(pattern), is(true));
    }

    @Test
    public void shouldNotParseManyLongRefusedPatternsAgainOnEveryFit() {
        // 180 refused patterns of about 1,000 characters each, together over the cache's character bound
        List<String> patterns = new ArrayList<>();
        for (int index = 0; index < 180; index++) {
            patterns.add("^[a-z]+(-[a-z]+)*-" + "x".repeat(950) + index + "-unique-to-the-many-refused-test$");
        }
        assertThat((long) patterns.size() * patterns.get(0).length(), greaterThan(PatternLengthFit.MAX_CACHED_CHARACTERS));
        long parsedBefore = PatternLengthFit.patternsParsed();
        for (int round = 0; round < 4; round++) {
            for (String pattern : patterns) {
                long left = pattern.length() + 1L;
                BoundedPattern.Reads reads = new BoundedPattern.Reads(left, null);
                assertThat(PatternLengthFit.fit(pattern, "ab", "ab", null, 60, null, 1_000, reads), nullValue());
                assertThat(reads.left(), is(left));
            }
        }
        // each is parsed once; the slack allows one clear of the shared cache by a test running beside this one
        assertThat(PatternLengthFit.patternsParsed() - parsedBefore, lessThanOrEqualTo(2L * patterns.size()));
    }

    @Test
    public void shouldParseAPatternOutsideTheSubsetOnce() {
        String pattern = "^(?=a)a+-unique-to-the-outside-once-test$";
        long parsedBefore = PatternLengthFit.patternsParsed();
        for (int attempt = 0; attempt < 100; attempt++) {
            assertThat(PatternLengthFit.fit(pattern, "ab", "ab", null, 60, null, 1_000, BoundedPattern.Reads.forRun()), nullValue());
        }
        assertThat(PatternLengthFit.patternsParsed(), is(parsedBefore + 1));
        assertThat(PatternLengthFit.patternCached(pattern), is(true));
    }

    @Test
    public void shouldKeepThePatternCacheTotalsEqualToTheEntriesItHolds() {
        String refused = "^[a-z]+(-[a-z]+)*-unique-to-the-cache-totals-test$";
        BoundedPattern.Reads few = new BoundedPattern.Reads(refused.length() + 1L, null);
        assertThat(PatternLengthFit.fit(refused, "ab", "ab", null, 60, null, 1_000, few), nullValue());
        assertThat(PatternLengthFit.cacheTotalsMatchEntries(), is(true));
        // the upgrade of the parsed-only entry, a second fit of the compiled one, and a pattern outside the subset
        for (int fit = 0; fit < 2; fit++) {
            assertThat(PatternLengthFit.fit(refused, "ab", "ab", null, 60, null, 1_000, BoundedPattern.Reads.forRun()), notNullValue());
            assertThat(PatternLengthFit.cacheTotalsMatchEntries(), is(true));
        }
        assertThat(PatternLengthFit.compile("^(?=a)a+-unique-to-the-cache-totals-test$"), nullValue());
        assertThat(PatternLengthFit.cacheTotalsMatchEntries(), is(true));
        // enough states to clear the cache at least once
        for (int index = 0; index < 100; index++) {
            String pattern = "(?:a?){2000}" + index + "-unique-to-the-cache-totals-test";
            if (index % 2 == 0) {
                BoundedPattern.Reads refusing = new BoundedPattern.Reads(pattern.length() + 1L, null);
                assertThat(PatternLengthFit.fit(pattern, "z", "z", null, 40, null, 1_000, refusing), nullValue());
            }
            assertThat(PatternLengthFit.compile(pattern), notNullValue());
            assertThat(PatternLengthFit.cacheTotalsMatchEntries(), is(true));
        }
    }

    @Test
    public void shouldMatchEachClassAtMostOncePerPosition() {
        StringBuilder members = new StringBuilder("b");
        for (int index = 0; index < 980; index++) {
            members.append((char) (0x4e00 + index));
        }
        String pattern = "(?:[" + members + "]?){200}42";
        long before = PatternLengthFit.classEvaluations();
        // no reader of the class takes x, so every one of them is tried at each position
        assertThat(PatternLengthFit.fit(pattern, "42", "x".repeat(40), null, 40, null, 1_000, BoundedPattern.Reads.forRun()), is("x".repeat(38) + "42"));
        long evaluations = PatternLengthFit.classEvaluations() - before;
        assertThat(evaluations, allOf(greaterThan(0L), lessThanOrEqualTo(40L)));
    }

    @Test
    public void shouldChargeMatchingAgainstEachClassAtEveryPosition() {
        StringBuilder members = new StringBuilder("b");
        for (int index = 0; index < 980; index++) {
            members.append((char) (0x4e00 + index));
        }
        PatternLengthFit.Automaton large = PatternLengthFit.compile("(?:[" + members + "]?){200}42");
        PatternLengthFit.Automaton small = PatternLengthFit.compile("(?:[b]?){200}42");
        assertThat(large.workPerPosition() - small.workPerPosition(), is(980L));
        // compiling the class and finding its first member are charged at its length for each character searched
        assertThat(large.setupWork() - small.setupWork(), greaterThanOrEqualTo(980L * 700));
    }

    @Test
    public void shouldBoundTheStatesThePatternCacheHolds() {
        for (int index = 0; index < 100; index++) {
            assertThat(PatternLengthFit.compile("(?:a?){2000}" + index + "-unique-to-the-cache-bound-test"), notNullValue());
            assertThat(PatternLengthFit.cachedStates(), lessThanOrEqualTo(PatternLengthFit.MAX_CACHED_STATES));
        }
    }

    @Test
    public void shouldBoundTheCharactersEachCacheHolds() {
        for (int index = 0; index < 300; index++) {
            StringBuilder members = new StringBuilder();
            for (int member = 0; member < 900; member++) {
                members.append((char) (0x4e00 + (index * 900 + member) % 0x5000));
            }
            String pattern = "^(?:[" + members + "]){1,2}" + index + "-unique-to-the-characters-bound-test$";
            long compiledBefore = PatternLengthFit.classesCompiled();
            // over its maximum length, so the class is compiled and the fit then gives nothing
            assertThat(PatternLengthFit.fit(pattern, "z", "z", null, null, 0, 1_000, BoundedPattern.Reads.forRun()), nullValue());
            assertThat(PatternLengthFit.classesCompiled(), is(compiledBefore + 1));
            assertThat(PatternLengthFit.cachedPatternCharacters(), lessThanOrEqualTo(PatternLengthFit.MAX_CACHED_CHARACTERS));
            assertThat(PatternLengthFit.cachedClassCharacters(), lessThanOrEqualTo(PatternLengthFit.MAX_CACHED_CHARACTERS));
        }
    }

    @Test
    public void shouldCompileAndChargeARepeatedClassOnce() {
        String repeated = "^" + ("[" + (char) 0x4e00 + "]").repeat(100) + "$";
        StringBuilder distinct = new StringBuilder("^");
        for (int index = 0; index < 100; index++) {
            distinct.append('[').append((char) (0x4e01 + index)).append(']');
        }
        long repeatedSetup = PatternLengthFit.compile(repeated).setupWork();
        long distinctSetup = PatternLengthFit.compile(distinct.append('$').toString()).setupWork();
        assertThat(repeatedSetup * 10, lessThan(distinctSetup));
    }

    @Test
    public void shouldGiveNothingWhenJavaDoesNotConfirmTheProposedValue() {
        String pattern = "^-?\\d+(\\.\\d+)?$";
        PatternLengthFit.Automaton automaton = PatternLengthFit.compile(pattern);
        long walk = automaton.setupWork() + 9 * automaton.workPerPosition();
        long confirmation = automaton.confirmationCostPerRead() * 9;
        // the automaton proposes -12.5000, but too few reads are left for java.util.regex to confirm it
        BoundedPattern.Reads unconfirmed = new BoundedPattern.Reads(walk + confirmation - 1, null);
        assertThat(PatternLengthFit.fit(pattern, "-12.5", "-12.5", null, 8, null, 1_000, unconfirmed), nullValue());
        assertThat(unconfirmed.left(), is(confirmation - 1));
        BoundedPattern.Reads confirmed = new BoundedPattern.Reads(walk + 2 * confirmation, null);
        assertThat(PatternLengthFit.fit(pattern, "-12.5", "-12.5", null, 8, null, 1_000, confirmed), is("-12.5000"));
    }

    @Test
    public void shouldGiveNothingWhenJavaDoesNotFindThePatternInTheProposedValue() {
        PatternLengthFit.Automaton automaton = PatternLengthFit.compile("^\\d+$");
        BoundedPattern.Reads reads = BoundedPattern.Reads.forRun();
        // a value the automaton would not propose, so the answer is java.util.regex's alone
        assertThat(PatternLengthFit.confirmed(automaton, "12a4", null, reads), is(false));
        assertThat(reads.left(), lessThan(BoundedPattern.READS_PER_RUN));
        assertThat(PatternLengthFit.confirmed(automaton, "1234", null, BoundedPattern.Reads.forRun()), is(true));
    }

    @Test
    public void shouldGiveTheSameValueOnEveryRun() {
        String first = fit("^[a-z0-9]+(-[a-z0-9]+)*$", "my-post-title", 40, null);
        for (int run = 0; run < 3; run++) {
            assertThat(fit("^[a-z0-9]+(-[a-z0-9]+)*$", "my-post-title", 40, null), is(first));
        }
    }
}
