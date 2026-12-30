package org.mockserver.openapi.examples;

import io.swagger.v3.oas.models.media.ComposedSchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.StringSchema;
import org.junit.Test;
import org.mockserver.openapi.examples.models.*;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

public class UniqueItemsTest {

    private static final int MANY = 99_000;

    private static ArrayExample repeated(Supplier<Example> item, int count) {
        ArrayExample array = new ArrayExample();
        for (int i = 0; i < count; i++) {
            array.add(item.get());
        }
        return array;
    }

    private static Set<String> distinct(ArrayExample array) {
        Set<String> values = new HashSet<>();
        array.getItems().forEach(item -> values.add(ExampleBuilder.exampleNode(item).toString()));
        return values;
    }

    @Test(timeout = 10_000)
    public void shouldMakeManyRepeatedIntegersDistinctInLinearTime() {
        ArrayExample array = repeated(() -> new IntegerExample(0), MANY);
        UniqueItems.makeUnique(array, new IntegerSchema());
        assertThat(distinct(array), hasSize(MANY));
        assertThat(ExampleBuilder.exampleNode(array.getItems().get(MANY - 1)).intValue(), is(MANY / 2));
    }

    @Test(timeout = 10_000)
    public void shouldMakeManyRepeatedStringsDistinctInLinearTime() {
        ArrayExample array = repeated(() -> new StringExample("some_string_value"), MANY);
        UniqueItems.makeUnique(array, new StringSchema());
        assertThat(distinct(array), hasSize(MANY));
    }

    @Test(timeout = 10_000)
    public void shouldStopAtTheCandidateLimitWhenFewValuesAreAllowed() {
        IntegerSchema bounded = new IntegerSchema();
        bounded.setMinimum(java.math.BigDecimal.ZERO);
        bounded.setMaximum(java.math.BigDecimal.TEN);
        ArrayExample integers = repeated(() -> new IntegerExample(0), MANY);
        UniqueItems.makeUnique(integers, bounded);
        assertThat(distinct(integers), hasSize(11));

        StringSchema enumeration = new StringSchema();
        enumeration.setEnum(List.of("a", "b", "c"));
        ArrayExample members = repeated(() -> new StringExample("a"), MANY);
        UniqueItems.makeUnique(members, enumeration);
        assertThat(distinct(members), containsInAnyOrder("\"a\"", "\"b\"", "\"c\""));
    }

    @Test
    public void shouldCountEveryCandidateTriedAgainstTheLimit() {
        IntegerSchema bounded = new IntegerSchema();
        bounded.setMinimum(java.math.BigDecimal.ZERO);
        bounded.setMaximum(java.math.BigDecimal.TEN);
        // 1 to 10 are accepted, then the sequence ends
        assertThat(UniqueItems.makeUnique(repeated(() -> new IntegerExample(0), MANY), bounded), is(11L));

        StringSchema neverMatched = new StringSchema();
        neverMatched.setPattern("^x$");
        // every variant of x breaks the pattern, so the sequence ends after 16 rejected in a row
        assertThat(UniqueItems.makeUnique(repeated(() -> new StringExample("x"), MANY), neverMatched), is(17L));

        // an unbounded sequence with every candidate accepted takes one per repeated item
        assertThat(UniqueItems.makeUnique(repeated(() -> new IntegerExample(0), MANY), new IntegerSchema()), is((long) MANY - 1));
    }

    @Test
    public void shouldStopAtTheCandidateLimit() {
        StringSchema everyFifth = new StringSchema();
        everyFifth.setPattern("[05]$");
        // only x5, x10, x15... match, so the 98,999 repeated items would need about 495,000 candidates
        ArrayExample array = repeated(() -> new StringExample("x"), MANY);
        assertThat(UniqueItems.makeUnique(array, everyFifth), is(UniqueItems.candidateLimit(MANY)));
        assertThat(distinct(array), hasSize(lessThan(MANY)));
    }

    @Test(timeout = 10_000)
    public void shouldEndTheSequenceWhenAPatternCheckRunsOutOfReads() {
        StringSchema backtracking = new StringSchema();
        backtracking.setPattern("^a*a*a*a*a*a*a*b$");
        // every variant ends in a digit, so each check backtracks until its reads run out
        ArrayExample array = repeated(() -> new StringExample("a".repeat(40)), 3);
        BoundedPattern.Reads reads = BoundedPattern.Reads.forRun();
        assertThat(UniqueItems.makeUnique(array, backtracking, java.util.function.UnaryOperator.identity(), reads), is(1L));
        assertThat(reads.left(), is(BoundedPattern.READS_PER_RUN - BoundedPattern.READS_PER_CHECK));

        // a pattern outside the subset BoundedPattern runs ends the sequence without being run
        StringSchema nested = new StringSchema();
        nested.setPattern("^([A-Za-z]+ ?){1,50}$");
        BoundedPattern.Reads unused = BoundedPattern.Reads.forRun();
        assertThat(UniqueItems.makeUnique(repeated(() -> new StringExample("Lorem ipsum"), 3), nested, java.util.function.UnaryOperator.identity(), unused), is(1L));
        assertThat(unused.left(), is(BoundedPattern.READS_PER_RUN));
    }

    @Test
    public void shouldKeepTheConstraintsOfAnAllOfMember() {
        StringSchema member = new StringSchema();
        member.setMaxLength(5);
        ComposedSchema allOf = new ComposedSchema();
        allOf.addAllOfItem(member);
        ArrayExample array = repeated(() -> new StringExample("cupid"), 3);
        UniqueItems.makeUnique(array, allOf);
        assertThat(distinct(array), containsInAnyOrder("\"cupid\"", "\"cupi1\"", "\"cupi2\""));
    }

    @Test
    public void shouldGiveNoCandidatesWhenTheConstraintsOfComposedItemsAreUnknown() {
        StringSchema shortText = new StringSchema();
        shortText.setMaxLength(5);
        StringSchema lowerCase = new StringSchema();
        lowerCase.setPattern("^[a-z]+$");
        ComposedSchema oneOf = new ComposedSchema();
        oneOf.addOneOfItem(shortText);
        ComposedSchema twoConstrained = new ComposedSchema();
        twoConstrained.addAllOfItem(shortText);
        twoConstrained.addAllOfItem(lowerCase);
        for (ComposedSchema composed : List.of(oneOf, twoConstrained)) {
            ArrayExample array = repeated(() -> new StringExample("cupid"), 3);
            assertThat(UniqueItems.makeUnique(array, composed), is(1L));
            assertThat(distinct(array), hasSize(1));
        }
    }

    @Test
    public void shouldStayWithinTheLimitWhenMostCandidatesAreTaken() {
        // the first half holds -24750 to 24749, so the first 49,500 candidates from 0 are all taken
        ArrayExample array = new ArrayExample();
        for (int i = 0; i < MANY; i++) {
            array.add(new IntegerExample(i < MANY / 2 ? i - MANY / 4 : 0));
        }
        assertThat(UniqueItems.makeUnique(array, new IntegerSchema()), lessThanOrEqualTo(UniqueItems.candidateLimit(MANY)));
        assertThat(distinct(array), hasSize(MANY));
    }

    @Test
    public void shouldFinishTheSequenceWhenThePatternOverflowsTheStack() throws Exception {
        StringSchema items = new StringSchema();
        items.setPattern("^([a-z0-9]|-)+$");
        String value = "a".repeat(20_000);
        long[] tried = {-1};
        Throwable[] failure = {null};
        Thread small = new Thread(null, () -> {
            try {
                tried[0] = UniqueItems.makeUnique(repeated(() -> new StringExample(value), 3), items);
            } catch (Throwable throwable) {
                failure[0] = throwable;
            }
        }, "small-stack", 256 * 1024);
        small.start();
        small.join();
        assertThat(String.valueOf(failure[0]), failure[0], nullValue());
        assertThat(tried[0], is(1L));
    }

    @Test
    public void shouldGiveVariantsThatKeepTheFormat() {
        assertThat(variants("www.mockserver.com", "hostname", null), contains("h1.www.mockserver.com", "h2.www.mockserver.com"));
        assertThat(variants("https://www.mockserver.com", "uri", null), contains("https://www.mockserver.com/1", "https://www.mockserver.com/2"));
        assertThat(variants("2001:db8::1", "ipv6", null), contains("2001:db8::2", "2001:db8::3"));
        assertThat(variants("192.0.2.255", "ipv4", null), contains("192.0.3.0", "192.0.3.1"));
        assertThat(variants("aaaaa@a.co", "email", 10), contains("aaaa1@a.co", "aaaa2@a.co"));
        assertThat(variants("s", null, 1), contains("1", "2"));
        assertThat(UniqueItems.variant("s", null, 61, 1), is("Z"));
        assertThat(UniqueItems.variant("s", null, 62, 1), nullValue());
    }

    private static final String EMOJI = new String(Character.toChars(0x1F600));

    @Test
    public void shouldWriteDigitsOverTheEndOfAVariantWithoutSplittingASurrogatePair() {
        assertThat(UniqueItems.variant("a" + EMOJI + "b", null, 1, 3), is("a" + EMOJI + "1"));
        assertThat(UniqueItems.variant("ab" + EMOJI + "c@a.co", "email", 1, 9), is("ab" + EMOJI + "1@a.co"));
        // the local part's 64 characters end inside the emoji
        assertThat(UniqueItems.variant("a".repeat(62) + EMOJI + "b@a.co", "email", 1, null), is("a".repeat(62) + "1@a.co"));
    }

    @Test
    public void shouldKeepItemsWithAnEmojiDistinctWithinTheirLengthInCodePoints() {
        StringSchema items = new StringSchema();
        items.setMinLength(3);
        items.setMaxLength(3);
        ArrayExample array = repeated(() -> new StringExample("a" + EMOJI + "b"), 3);
        UniqueItems.makeUnique(array, items);
        List<String> values = array.getItems().stream().map(item -> ((StringExample) item).getValue()).collect(Collectors.toList());
        assertThat(values, contains("a" + EMOJI + "b", "a" + EMOJI + "1", "a" + EMOJI + "2"));
    }

    @Test
    public void shouldKeepSingleCharacterItemsDistinctPastTen() {
        StringSchema items = new StringSchema();
        items.setMaxLength(1);
        ArrayExample array = repeated(() -> new StringExample("s"), 40);
        UniqueItems.makeUnique(array, items);
        assertThat(distinct(array), hasSize(40));
    }

    private static List<String> variants(String value, String format, Integer maxLength) {
        return List.of(UniqueItems.variant(value, format, 1, maxLength), UniqueItems.variant(value, format, 2, maxLength));
    }
}
