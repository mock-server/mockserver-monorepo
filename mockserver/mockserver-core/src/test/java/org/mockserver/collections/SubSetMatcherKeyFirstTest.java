package org.mockserver.collections;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.BinaryHeaderValueNormalizer;
import org.mockserver.matchers.MatchDifference;
import org.mockserver.matchers.RegexStringMatcher;
import org.mockserver.model.NottableString;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.NottableOptionalString.optional;
import static org.mockserver.model.NottableSchemaString.schemaString;
import static org.mockserver.model.NottableString.not;
import static org.mockserver.model.NottableString.string;

/**
 * {@link SubSetMatcher} compares a value only once its key matches. Every combination of subset and superset here
 * gets the same verdict as {@link #comparingEveryValue}, the earlier form that compared every value and then checked
 * the key, with and without base64-padding normalisation.
 */
public class SubSetMatcherKeyFirstTest {

    private static final MockServerLogger LOGGER = new MockServerLogger();
    private static final RegexStringMatcher REGEX_STRING_MATCHER = new RegexStringMatcher(LOGGER, false);

    private static final List<NottableString> MATCHER_KEYS = Arrays.asList(
        string("a"), string("x-bin"), not("a"), string("a.*"), optional("a"), schemaString("{\"type\":\"string\",\"pattern\":\"^a\"}")
    );
    private static final List<NottableString> MATCHER_VALUES = Arrays.asList(
        string("1"), not("1"), string("[12]"), string("YQ=="),
        schemaString("{\"type\":\"string\",\"enum\":[\"1\"]}"), schemaString("{\"type\":\"string\",\"enum\":[\"1\"]}", true)
    );
    private static final List<String> ACTUAL_KEYS = Arrays.asList("a", "ab", "b", "x-bin");
    private static final List<String> ACTUAL_VALUES = Arrays.asList("1", "2", "3", "YQ", "YQ==");

    @Test
    public void shouldReachTheSameVerdictAsComparingEveryValue() {
        List<ImmutableEntry> matcherEntries = new ArrayList<>();
        for (NottableString key : MATCHER_KEYS) {
            for (NottableString value : MATCHER_VALUES) {
                matcherEntries.add(ImmutableEntry.entry(REGEX_STRING_MATCHER, key, value));
            }
        }
        List<List<ImmutableEntry>> subsets = new ArrayList<>();
        for (ImmutableEntry entry : matcherEntries) {
            subsets.add(Collections.singletonList(entry));
        }
        List<ImmutableEntry> pairable = matcherEntries.subList(0, 12);
        for (ImmutableEntry first : pairable) {
            for (ImmutableEntry second : pairable) {
                subsets.add(Arrays.asList(first, second));
            }
        }
        List<ImmutableEntry> actualEntries = new ArrayList<>();
        for (String key : ACTUAL_KEYS) {
            for (String value : ACTUAL_VALUES) {
                actualEntries.add(ImmutableEntry.entry(REGEX_STRING_MATCHER, key, value));
            }
        }
        List<List<ImmutableEntry>> supersets = new ArrayList<>();
        supersets.add(Collections.emptyList());
        for (ImmutableEntry first : actualEntries) {
            supersets.add(Collections.singletonList(first));
            for (ImmutableEntry second : actualEntries) {
                supersets.add(Arrays.asList(first, second));
            }
        }

        int cases = 0;
        int matched = 0;
        for (boolean binaryHeaderNormalization : new boolean[]{false, true}) {
            for (List<ImmutableEntry> subset : subsets) {
                for (List<ImmutableEntry> superset : supersets) {
                    boolean expected = comparingEveryValue(subset, superset, binaryHeaderNormalization);
                    MatchDifference context = new MatchDifference(true, request());
                    boolean actual = SubSetMatcher.containsSubset(LOGGER, context, REGEX_STRING_MATCHER, subset, superset, binaryHeaderNormalization);
                    if (actual != expected) {
                        throw new AssertionError("subset " + subset + " of " + superset + " normalising " + binaryHeaderNormalization + " was " + actual);
                    }
                    cases++;
                    matched += actual ? 1 : 0;
                }
            }
        }
        assertThat(cases, greaterThan(100_000));
        assertThat(matched, greaterThan(1_000));
        assertThat(cases - matched, greaterThan(1_000));
    }

    /**
     * The earlier form of {@link SubSetMatcher#containsSubset}, which compared every value with the matcher value
     * before checking whether the keys matched.
     */
    private static boolean comparingEveryValue(List<ImmutableEntry> subset, List<ImmutableEntry> superset, boolean binaryHeaderNormalization) {
        boolean[] matchedSupersetIndexes = new boolean[superset.size()];
        int distinctMatchedCount = 0;
        int subsetRequiredSize = 0;
        for (ImmutableEntry subsetItem : subset) {
            NottableString matcherKey = subsetItem.getKey();
            NottableString matcherValue = subsetItem.getValue();
            boolean subsetItemMatchedAny = false;
            for (int i = 0; i < superset.size(); i++) {
                ImmutableEntry matchedItem = superset.get(i);
                boolean keyMatches = REGEX_STRING_MATCHER.matches(LOGGER, null, matcherKey, matchedItem.getKey());
                NottableString matchedValue = matchedItem.getValue();
                boolean valueMatches;
                if (keyMatches && binaryHeaderNormalization && BinaryHeaderValueNormalizer.shouldNormalize(matcherKey, matchedItem.getKey(), matcherValue, matchedValue)) {
                    valueMatches = BinaryHeaderValueNormalizer.matchesIgnoringPadding(REGEX_STRING_MATCHER, LOGGER, null, matcherValue, matchedValue);
                } else {
                    valueMatches = REGEX_STRING_MATCHER.matches(LOGGER, null, matcherValue, matchedValue);
                }
                if (keyMatches && valueMatches) {
                    subsetItemMatchedAny = true;
                    if (!matchedSupersetIndexes[i]) {
                        matchedSupersetIndexes[i] = true;
                        distinctMatchedCount++;
                    }
                }
            }
            boolean optionalAndNotPresent = subsetItem.isOptional() && !containsKey(subsetItem, superset);
            boolean nottedAndPresent = nottedAndPresent(subsetItem, superset);
            if ((!optionalAndNotPresent && !subsetItemMatchedAny) || nottedAndPresent) {
                return false;
            }
            if (subsetItem.isNotOptional() && subsetItem.isNotNotted()) {
                subsetRequiredSize++;
            }
        }
        return distinctMatchedCount >= subsetRequiredSize;
    }

    private static boolean containsKey(ImmutableEntry matcherItem, List<ImmutableEntry> matchedList) {
        for (ImmutableEntry matchedItem : matchedList) {
            if (REGEX_STRING_MATCHER.matches(matcherItem.getKey(), matchedItem.getKey())) {
                return true;
            }
        }
        return false;
    }

    private static boolean nottedAndPresent(ImmutableEntry matcherItem, List<ImmutableEntry> matchedList) {
        if (matcherItem.getKey().isNot()) {
            NottableString unNottedMatcherItemKey = string(matcherItem.getKey().getValue());
            for (ImmutableEntry matchedItem : matchedList) {
                if (!matchedItem.getKey().isNot() && REGEX_STRING_MATCHER.matches(unNottedMatcherItemKey, matchedItem.getKey())) {
                    return true;
                }
            }
        }
        return false;
    }
}
