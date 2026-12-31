package org.mockserver.matchers;

import org.mockserver.logging.MockServerLogger;

/**
 * Sorts what a body matcher caught while it evaluated. A body that cannot be read as the document the
 * matcher expects (not XML, not JSON, absent) is a decided non-match, which a negation inverts. Any other
 * failure, such as an internal error, a stack overflow or a custom matcher that throws, decides nothing:
 * it is recorded with {@link MatchIndeterminacy} and is a non-match whether or not the matcher is negated.
 */
final class CaughtMatchFailure {

    static final String UNDECIDED = "failed without deciding, so it does not match even when negated";
    // a cause chain is short; the bound only stops a chain that loops back on itself
    private static final int MAX_CAUSES = 32;

    private CaughtMatchFailure() {
    }

    /**
     * Record {@code throwable} as undecided and describe it on {@code context}.
     *
     * @return {@code false}, the non-match an undecided result always is
     */
    static boolean undecided(MockServerLogger mockServerLogger, MatchDifference context, Throwable throwable, String kind, Object expected, Object found) {
        MatchIndeterminacy.record();
        if (context != null) {
            context.addDifference(mockServerLogger, throwable, kind + " match undecided expected:{}found:{}because:{}", expected, found, UNDECIDED + ": " + throwable);
        }
        return false;
    }

    /**
     * @return {@code true} when {@code throwable}, or any of its causes, is one of {@code types}
     */
    @SafeVarargs
    static boolean isCausedBy(Throwable throwable, Class<? extends Throwable>... types) {
        Throwable current = throwable;
        for (int i = 0; current != null && i < MAX_CAUSES; i++) {
            for (Class<? extends Throwable> type : types) {
                if (type.isInstance(current)) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }
}
