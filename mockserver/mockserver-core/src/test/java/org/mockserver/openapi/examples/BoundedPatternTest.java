package org.mockserver.openapi.examples;

import org.junit.Test;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

public class BoundedPatternTest {

    @Test
    public void shouldFindAMatchAndSpendOnlyTheReadsItUsed() {
        BoundedPattern.Reads reads = BoundedPattern.Reads.forRun();
        assertThat(BoundedPattern.find(BoundedPattern.compile("^a+$"), "aaa", reads), is(true));
        assertThat(BoundedPattern.find(BoundedPattern.compile("^b"), "aaa", reads), is(false));
        assertThat(reads.left(), allOf(lessThan(BoundedPattern.READS_PER_RUN), greaterThan(BoundedPattern.READS_PER_RUN - 100)));
    }

    @Test(timeout = 10_000)
    public void shouldGiveUnknownWhenACheckRunsOutOfReads() {
        BoundedPattern.Reads reads = BoundedPattern.Reads.forRun();
        // in the subset (no nested quantifier), but it backtracks polynomially, reading as it goes
        BoundedPattern.Compiled backtracking = BoundedPattern.compile("^a*a*a*a*a*a*a*b$");
        assertThat(BoundedPattern.find(backtracking, "a".repeat(40) + "1", reads), nullValue());
        assertThat(reads.left(), is(BoundedPattern.READS_PER_RUN - BoundedPattern.READS_PER_CHECK));
    }

    @Test
    public void shouldGiveUnknownOnceTheRunOrTheImportHasNoReadsLeft() {
        assertThat(BoundedPattern.find(BoundedPattern.compile("a"), "a", new BoundedPattern.Reads(0, null)), nullValue());
        BoundedPattern.Reads importTotal = new BoundedPattern.Reads(100, null);
        BoundedPattern.Reads first = new BoundedPattern.Reads(BoundedPattern.READS_PER_RUN, importTotal);
        assertThat(BoundedPattern.find(BoundedPattern.compile("^a+$"), "aaa", first), is(true));
        assertThat(importTotal.left(), lessThan(100L));
        // a later run of the same import has only what the import has left
        assertThat(new BoundedPattern.Reads(BoundedPattern.READS_PER_RUN, importTotal).left(), is(importTotal.left()));
        BoundedPattern.Reads spentImport = new BoundedPattern.Reads(BoundedPattern.READS_PER_RUN, new BoundedPattern.Reads(0, null));
        assertThat(BoundedPattern.find(BoundedPattern.compile("a"), "a", spentImport), nullValue());
    }

    @Test
    public void shouldChargeEveryRunOfAnImportToTheImportTotal() {
        GenerationBudget importTotal = GenerationBudget.importTotal(1_000, 1_000, 1_000);
        GenerationBudget firstRun = new GenerationBudget(100, 100, importTotal);
        assertThat(importTotal.patternReads().left(), is(BoundedPattern.READS_PER_IMPORT));
        assertThat(firstRun.patternReads().left(), is(BoundedPattern.READS_PER_RUN));
        assertThat(BoundedPattern.find(BoundedPattern.compile("^a*a*a*a*a*a*a*b$"), "a".repeat(40) + "1", firstRun.patternReads()), nullValue());
        assertThat(importTotal.patternReads().left(), is(BoundedPattern.READS_PER_IMPORT - BoundedPattern.READS_PER_CHECK));
        // a run without an import, such as a response the synthesizer builds, has only its own reads
        assertThat(new GenerationBudget(100, 100, null).patternReads().left(), is(BoundedPattern.READS_PER_RUN));
    }

    @Test(timeout = 10_000)
    public void shouldGiveUnknownWithoutMatchingForRepeatsThatReadNothing() {
        String emptyRepeats = "(?:(?:(?:){1000}){1000}){1000}y";
        assertThat(BoundedPattern.repetitionCost(emptyRepeats), greaterThan(BoundedPattern.READS_PER_CHECK));
        assertThat(BoundedPattern.find(BoundedPattern.compile(emptyRepeats), "x", BoundedPattern.Reads.forRun()), nullValue());
    }

    @Test
    public void shouldCostOrdinaryPatternsLittle() {
        assertThat(BoundedPattern.repetitionCost("^[A-Za-z ]{1,50}$"), is(52L));
        assertThat(BoundedPattern.repetitionCost("^[a-z]{2,8}\\{3}\\p{L}{4}[{}]{9}$"), lessThan(100L));
        assertThat(BoundedPattern.repetitionCost("^\\d{1,3}\\.\\d{1,3}$|^x{1,}$"), lessThan(100L));
        assertThat(BoundedPattern.repetitionCost("a{99999999999999999999}"), is(Long.MAX_VALUE));
    }

    @Test
    public void shouldCacheCompiledPatternsAndNeverRunOnesOverTheMaximumLength() {
        // another test can clear the shared cache between two calls, so a cached pattern is looked for a few times
        boolean cached = false;
        for (int attempt = 0; attempt < 5 && !cached; attempt++) {
            cached = BoundedPattern.compile("^cached[0-9]$") == BoundedPattern.compile("^cached[0-9]$");
        }
        assertThat(cached, is(true));
        String tooLong = "^" + "a".repeat(BoundedPattern.MAX_PATTERN_LENGTH) + "$";
        assertThat(BoundedPattern.find(BoundedPattern.compile(tooLong), "a".repeat(BoundedPattern.MAX_PATTERN_LENGTH), BoundedPattern.Reads.forRun()), nullValue());
        assertThat(BoundedPattern.compile("(unclosed"), nullValue());
    }

    @Test(timeout = 10_000)
    public void shouldChargeTheStepsThatReadNothingAtEveryStartingPlace() {
        // in the subset, and costs about 1,000 between two reads, but find retries it at each of 2001 places
        String emptyRepeat = "(?:){1000}z$";
        assertThat(BoundedPattern.repetitionCost(emptyRepeat), lessThan(BoundedPattern.READS_PER_CHECK));
        BoundedPattern.Reads reads = BoundedPattern.Reads.forRun();
        assertThat(BoundedPattern.find(BoundedPattern.compile(emptyRepeat), "a".repeat(2000), reads), nullValue());
        assertThat(reads.left(), is(BoundedPattern.READS_PER_RUN - BoundedPattern.READS_PER_CHECK));
        assertThat(BoundedPattern.find(BoundedPattern.compile(emptyRepeat), "z", BoundedPattern.Reads.forRun()), is(true));
    }

    @Test
    public void shouldRunOnlyTheSafeSubsetOfPatterns() {
        for (String outside : List.of(
            "(?x)(?:(?:(?:) {1000}) {1000}) {1000}y", "(?ix:a b)", "(?i)ab",
            "[\\Q[\\E]?(?:(?:(?:){1000}){1000}){100}z]", "\\c[?(?:(?:(?:){1000}){1000}){100}z",
            "(?:a(?:(?:){25}){27})*z$", "(?:(?:){1000}){998}z$", "^([A-Za-z]+ ?){1,50}$", "(a+)+", "((a)*)*", "a{2}{3}", "a**",
            "[a[b]]", "[a&&b]", "[\\Qa\\E]", "(?=a)", "(?<n>a)", "(a)\\1", "\\Qa\\E", "\\R", "a{,2}", "a{1" + " ".repeat(50) + "}",
            "*a", "(|*)", "(a", "a)", "\\",
            "(?:)?".repeat(40) + "\\z", "(|)".repeat(40) + "\\z", "()??".repeat(40) + "\\z", "(?:)??".repeat(40) + "\\z", "(?:|)".repeat(26) + "\\z",
            "(?:|a)", "(?:a|)", "(?:^|a)", "x?|y", "(^)*", "(?:){1,2}", "(?:){2,}", "(\\b)+", "(?:a?)+", "(a*|b)", "a{99999999999999999999,}", "^-?\\d+(\\.\\d+)?$")) {
            assertThat(outside, BoundedPattern.repetitionCost(outside), is(Long.MAX_VALUE));
        }
        for (String inside : List.of("^[a-z]{2,8}$", "^\\d{3}-\\d{4}$", "^[\\p{L} .'-]+$", "^(a|b)+$", "^(?:[A-Z][a-z]*)$", "^[^@\\s]+@\\w+\\.\\w{2,}$",
            "^\\u00e9\\x41?$", "\\bword\\b", "^[]a]$", "^a*?b+?c??$", "^(?:){3}$", "^(?:){2,2}$", "^(?:a|b)?$", "^(https?|ftp)://", "^(?:^a|b)$")) {
            assertThat(inside, BoundedPattern.repetitionCost(inside), lessThan(100L));
        }
        assertThat(BoundedPattern.find(BoundedPattern.compile("(?:a(?:(?:){25}){27})*z$"), "z", BoundedPattern.Reads.forRun()), nullValue());
    }

    @Test(timeout = 10_000)
    public void shouldCostA300KilobytePatternInLinearTime() {
        for (String pattern : List.of("a{1}".repeat(75_000), "a{1,2}{".repeat(50_000), "(a".repeat(150_000), "[{]".repeat(100_000), "\\p{L}".repeat(50_000))) {
            assertThat(BoundedPattern.repetitionCost(pattern), greaterThan(0L));
        }
    }

    @Test
    public void shouldTreatAPatternJavaCannotCompileAsMatching() {
        assertThat(ExampleConstraints.matchesPattern("(unclosed", "anything", BoundedPattern.Reads.forRun()), is(true));
    }
}
