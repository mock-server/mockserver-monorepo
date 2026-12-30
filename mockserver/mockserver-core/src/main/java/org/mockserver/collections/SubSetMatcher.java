package org.mockserver.collections;

import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.BinaryHeaderValueNormalizer;
import org.mockserver.matchers.MatchDifference;
import org.mockserver.matchers.RegexStringMatcher;
import org.mockserver.model.NottableSchemaString;
import org.mockserver.model.NottableString;

import java.util.List;

import static org.mockserver.model.NottableString.string;

public class SubSetMatcher {

    public static final int MATCHES = 0;
    public static final int DOES_NOT_MATCH = 1;
    /**
     * Does not match because the entry's key is present but every value of it failed the entry's schema, which
     * recorded why.
     */
    public static final int SCHEMA_VALUE_DOES_NOT_MATCH = 2;

    // the request key whose value a schema is being checked against: matching is synchronous on one thread, and a
    // thread-local, unlike a context field, costs a context that checks no schema value nothing
    private static final ThreadLocal<NottableString> SCHEMA_VALUE_KEY = new ThreadLocal<>();

    /**
     * The request key (a header, query parameter or cookie name) whose value is being checked against a schema on
     * this thread, or null, so the schema's problems name it and a credential's value is not shown.
     */
    public static NottableString schemaValueKey() {
        return SCHEMA_VALUE_KEY.get();
    }

    static void schemaValueKey(NottableString key) {
        SCHEMA_VALUE_KEY.set(key);
    }

    static boolean containsSubset(MockServerLogger mockServerLogger, MatchDifference context, RegexStringMatcher regexStringMatcher, List<ImmutableEntry> subset, List<ImmutableEntry> superset) {
        return containsSubset(mockServerLogger, context, regexStringMatcher, subset, superset, false);
    }

    static boolean containsSubset(MockServerLogger mockServerLogger, MatchDifference context, RegexStringMatcher regexStringMatcher, List<ImmutableEntry> subset, List<ImmutableEntry> superset, boolean binaryHeaderNormalization) {
        return subsetMatch(mockServerLogger, context, regexStringMatcher, subset, superset, binaryHeaderNormalization) == MATCHES;
    }

    /**
     * @param binaryHeaderNormalization when true, the value comparison for an entry whose key is a
     *                                  gRPC binary metadata key ({@code -bin}) ignores base64
     *                                  padding — see {@link BinaryHeaderValueNormalizer}. Enabled
     *                                  only for header maps, so query-string and path parameter
     *                                  matching is unchanged.
     */
    static int subsetMatch(MockServerLogger mockServerLogger, MatchDifference context, RegexStringMatcher regexStringMatcher, List<ImmutableEntry> subset, List<ImmutableEntry> superset, boolean binaryHeaderNormalization) {
        int supersetSize = superset.size();
        // Tracks the DISTINCT superset indexes matched across ALL subset entries. The invariant this
        // preserves (previously held by a HashSet<Integer> of boxed indexes) is that a single superset
        // entry may not satisfy two different subset entries, so the count of distinct matched indexes
        // must reach the number of required (non-optional, non-notted) subset entries for a match.
        boolean[] matchedSupersetIndexes = new boolean[supersetSize];
        int distinctMatchedCount = 0;
        int subsetRequiredSize = 0;
        for (ImmutableEntry subsetItem : subset) {
            NottableString matcherKey = subsetItem.getKey();
            NottableString matcherValue = subsetItem.getValue();
            boolean subsetItemMatchedAny = false;
            // only a schema value is told which key it is checked for, so other values cost nothing more
            boolean schemaValue = context != null && matcherValue instanceof NottableSchemaString;
            boolean schemaValueChecked = false;
            try {
                for (int i = 0; i < supersetSize; i++) {
                    ImmutableEntry matchedItem = superset.get(i);
                    // a value is only compared for a matching key, so an entry costs one key comparison otherwise
                    if (!regexStringMatcher.matches(mockServerLogger, context, matcherKey, matchedItem.getKey())) {
                        continue;
                    }
                    NottableString matchedValue = matchedItem.getValue();
                    if (schemaValue) {
                        SCHEMA_VALUE_KEY.set(matchedItem.getKey());
                        schemaValueChecked = true;
                    }
                    boolean valueMatches;
                    if (binaryHeaderNormalization && BinaryHeaderValueNormalizer.shouldNormalize(matcherKey, matchedItem.getKey(), matcherValue, matchedValue)) {
                        valueMatches = BinaryHeaderValueNormalizer.matchesIgnoringPadding(
                            regexStringMatcher, mockServerLogger, context, matcherValue, matchedValue);
                    } else {
                        valueMatches = regexStringMatcher.matches(mockServerLogger, context, matcherValue, matchedValue);
                    }
                    if (valueMatches) {
                        subsetItemMatchedAny = true;
                        if (!matchedSupersetIndexes[i]) {
                            matchedSupersetIndexes[i] = true;
                            distinctMatchedCount++;
                        }
                    }
                }
            } finally {
                if (schemaValue) {
                    SCHEMA_VALUE_KEY.set(null);
                }
            }
            boolean optionalAndNotPresent = subsetItem.isOptional() && !containsKey(regexStringMatcher, subsetItem, superset);
            boolean nottedAndPresent = nottedAndPresent(regexStringMatcher, subsetItem, superset);
            if ((!optionalAndNotPresent && !subsetItemMatchedAny) || nottedAndPresent) {
                return !nottedAndPresent && schemaValueChecked ? SCHEMA_VALUE_DOES_NOT_MATCH : DOES_NOT_MATCH;
            }
            if (subsetItem.isNotOptional() && subsetItem.isNotNotted()) {
                subsetRequiredSize++;
            }
        }
        return distinctMatchedCount >= subsetRequiredSize ? MATCHES : DOES_NOT_MATCH;
    }

    private static boolean containsKey(RegexStringMatcher regexStringMatcher, ImmutableEntry matcherItem, List<ImmutableEntry> matchedList) {
        for (ImmutableEntry matchedItem : matchedList) {
            if (regexStringMatcher.matches(matcherItem.getKey(), matchedItem.getKey())) {
                return true;
            }
        }
        return false;
    }

    private static boolean nottedAndPresent(RegexStringMatcher regexStringMatcher, ImmutableEntry matcherItem, List<ImmutableEntry> matchedList) {
        if (matcherItem.getKey().isNot()) {
            NottableString unNottedMatcherItemKey = string(matcherItem.getKey().getValue());
            for (ImmutableEntry matchedItem : matchedList) {
                if (!matchedItem.getKey().isNot()) {
                    if (regexStringMatcher.matches(unNottedMatcherItemKey, matchedItem.getKey())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

}
