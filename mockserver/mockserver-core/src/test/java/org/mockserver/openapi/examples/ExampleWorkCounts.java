package org.mockserver.openapi.examples;

/**
 * The work counters of the package-private example generators, for tests in other packages. Each counts only the
 * calling thread's work, so a test reads it before and after the call it checks.
 */
public final class ExampleWorkCounts {

    private ExampleWorkCounts() {
    }

    /** @see BoundedPattern#checksRefusedUpFront() */
    public static long patternChecksRefusedUpFront() {
        return BoundedPattern.checksRefusedUpFront();
    }

    /** @see BoundedPattern#checksRun() */
    public static long patternChecksRun() {
        return BoundedPattern.checksRun();
    }

    /** @see SampleDataGenerator#generationsRefused() */
    public static long patternGenerationsRefused() {
        return SampleDataGenerator.generationsRefused();
    }

    /** @see PatternLengthFit#patternsParsed() */
    public static long lengthFitPatternsParsed() {
        return PatternLengthFit.patternsParsed();
    }

    /** @see PatternLengthFit#patternsCompiled() */
    public static long lengthFitPatternsCompiled() {
        return PatternLengthFit.patternsCompiled();
    }
}
