package org.mockserver.openapi.examples;

import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import org.junit.Test;
import org.mockserver.openapi.examples.models.ArrayExample;
import org.mockserver.openapi.examples.models.IntegerExample;
import org.mockserver.openapi.examples.models.ObjectExample;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;

public class ExampleConstraintsTest {

    private static final GenerationBudget BUDGET = GenerationOptions.forRun(null).getBudget();

    @Test
    public void shouldKeepAValueThatAlreadyFits() {
        String value = "some_string_value";
        assertThat(ExampleConstraints.fitLength(value, null, 1, 100, BUDGET), sameInstance(value));
        assertThat(ExampleConstraints.fitLength(value, "uuid", null, 3, BUDGET), sameInstance(value));
    }

    @Test
    public void shouldBuildHostnamesOfAnyLengthUpTo253() {
        for (int length : List.of(1, 63, 64, 65, 127, 128, 253)) {
            String hostname = ExampleConstraints.hostnameOfLength(length);
            assertThat(hostname.length(), is(length));
            assertThat(hostname, ExampleConstraints.satisfiesFormat("hostname", hostname), is(true));
        }
        assertThat(ExampleConstraints.hostnameOfLength(254), nullValue());
    }

    @Test
    public void shouldBuildEmailsOfAnyLengthFromSix() {
        for (int length : List.of(6, 10, 69, 70, 200, 318)) {
            String email = ExampleConstraints.emailOfLength(length);
            assertThat(email.length(), is(length));
            assertThat(email, ExampleConstraints.satisfiesFormat("email", email), is(true));
        }
        assertThat(ExampleConstraints.emailOfLength(5), nullValue());
        assertThat(ExampleConstraints.emailOfLength(319), nullValue());
    }

    private static final String EMOJI = new String(Character.toChars(0x1F600));

    @Test
    public void shouldFitAnEmailLocalPartWithoutSplittingASurrogatePair() {
        // the local part's 64 UTF-16 characters end inside the emoji
        String cut = ExampleConstraints.fitLength("a".repeat(63) + EMOJI + "b@example.com", "email", 100, null, BUDGET);
        assertThat(cut, is("a".repeat(64) + "@" + ExampleConstraints.hostnameOfLength(32) + ".co"));
        assertThat(cut.codePointCount(0, cut.length()), is(100));
        assertThat(cut, ExampleConstraints.satisfiesFormat("email", cut), is(true));
    }

    @Test
    public void shouldFitAnEmailWithAnEmojiToItsLengthInCodePoints() {
        String kept = ExampleConstraints.fitLength("abc" + EMOJI + "xmail@example.com", "email", null, 10, BUDGET);
        assertThat(kept, is("abc" + EMOJI + "x@a.co"));
        assertThat(kept.codePointCount(0, kept.length()), is(10));
        String padded = ExampleConstraints.emailOfLength(70, "a".repeat(62) + EMOJI + "bc");
        assertThat(padded, is("a".repeat(62) + EMOJI + "@" + ExampleConstraints.hostnameOfLength(3) + ".co"));
        assertThat(padded.codePointCount(0, padded.length()), is(70));
        assertThat(padded, ExampleConstraints.satisfiesFormat("email", padded), is(true));
    }

    @Test
    public void shouldFailOnAMinLengthAboveTheBudget() {
        GenerationBudget small = GenerationOptions.forRun(new GenerationOptions(null, null, null, 100, 10)).getBudget();
        assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleConstraints.fitLength("x", null, 11, null, small));
    }

    @Test
    public void shouldMoveANumberToAMultipleWithinTheBounds() {
        assertThat(ExampleConstraints.multipleOfWithin(new BigDecimal("260"), new BigDecimal("7"), null, null, true), comparesEqualTo(new BigDecimal("259")));
        assertThat(ExampleConstraints.multipleOfWithin(new BigDecimal("3"), new BigDecimal("7"), BigDecimal.ONE, null, true), comparesEqualTo(new BigDecimal("7")));
        assertThat(ExampleConstraints.multipleOfWithin(new BigDecimal("5"), new BigDecimal("1.5"), null, null, true), comparesEqualTo(new BigDecimal("3")));
        assertThat(ExampleConstraints.multipleOfWithin(new BigDecimal("727.56"), new BigDecimal("0.25"), null, null, false), comparesEqualTo(new BigDecimal("727.5")));
        // no multiple of 7 in [8, 13]
        assertThat(ExampleConstraints.multipleOfWithin(new BigDecimal("8"), new BigDecimal("7"), new BigDecimal("8"), new BigDecimal("13"), true), comparesEqualTo(new BigDecimal("8")));
    }

    @Test
    public void shouldOverlayAPatternPrefixOnTheFormatValue() {
        assertThat(ExampleConstraints.reconcilePatternAndFormat("^2030-", "date-time", "2030-", "2018-11-13T20:20:39+00:00", BoundedPattern.Reads.forRun()), is("2030-11-13T20:20:39+00:00"));
        // a valid format value from the pattern is kept
        assertThat(ExampleConstraints.reconcilePatternAndFormat("^2030-01-01$", "date", "2030-01-01", "2018-11-13", BoundedPattern.Reads.forRun()), is("2030-01-01"));
        // no value meets both, so the pattern wins
        assertThat(ExampleConstraints.reconcilePatternAndFormat("^x$", "date-time", "x", "2018-11-13T20:20:39+00:00", BoundedPattern.Reads.forRun()), is("x"));
    }

    @Test
    public void shouldLeaveItemsWithNoDistinctValueAsTheyAre() {
        ArrayExample array = new ArrayExample();
        array.add(new IntegerExample(1));
        array.add(new IntegerExample(1));
        IntegerSchema items = new IntegerSchema();
        items.setMinimum(BigDecimal.ONE);
        items.setMaximum(BigDecimal.ONE);
        UniqueItems.makeUnique(array, items);
        assertThat(array.getItems(), hasSize(2));
        assertThat(((IntegerExample) array.getItems().get(1)).getValue(), is(1));
    }

    @Test
    public void shouldValidateIpv6WithoutAResolver() {
        for (String valid : List.of("::", "::1", "2001:db8::1", "1:2:3:4:5:6:7:8", "::ffff:192.0.2.1", "fe80::1:2")) {
            assertThat(valid, ExampleConstraints.isIpv6(valid), is(true));
        }
        for (String invalid : List.of(".:a", "", ":", "1::2::3", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9", "12345::", "g::1", "::1.2.3", "1:2:3:4:5:6:7::8:9")) {
            assertThat(invalid, ExampleConstraints.isIpv6(invalid), is(false));
        }
    }

    @Test
    public void shouldBuildIpAddressesOfEveryLength() {
        for (int length = 7; length <= 15; length++) {
            String address = ExampleConstraints.ipv4OfLength(length);
            assertThat(address, address.length(), is(length));
            assertThat(address, ExampleConstraints.satisfiesFormat("ipv4", address), is(true));
        }
        for (int length = 2; length <= 39; length++) {
            String address = ExampleConstraints.ipv6OfLength(length);
            assertThat(address, address.length(), is(length));
            assertThat(address, ExampleConstraints.isIpv6(address), is(true));
        }
        assertThat(ExampleConstraints.ipv4OfLength(6), nullValue());
        assertThat(ExampleConstraints.ipv6OfLength(40), nullValue());
    }

    @Test
    public void shouldKeepRequiredPropertiesFirstUnderMaxProperties() {
        Map<String, Schema> properties = new LinkedHashMap<>();
        properties.put("a", new StringSchema());
        properties.put("b", new StringSchema());
        properties.put("c", new StringSchema());
        ObjectSchema schema = new ObjectSchema();
        schema.setProperties(properties);
        schema.setMaxProperties(1);
        schema.setRequired(List.of("c"));
        assertThat(ExampleConstraints.propertyNames(schema, properties, ExampleBuilder.Direction.UNSPECIFIED), contains("c"));
        schema.setMaxProperties(null);
        assertThat(ExampleConstraints.propertyNames(schema, properties, ExampleBuilder.Direction.UNSPECIFIED), sameInstance(properties.keySet()));
    }

    @Test
    public void shouldCapAdditionalPropertiesAtMaxProperties() {
        ObjectSchema schema = new ObjectSchema();
        schema.setAdditionalProperties(new StringSchema());
        schema.setMaxProperties(2);
        ObjectExample example = (ObjectExample) ExampleBuilder.fromSchema(schema, Map.of());
        assertThat(example.keySet(), contains("additionalProp1", "additionalProp2"));
    }

    @Test
    public void shouldMakeEnumItemsUnique() {
        StringSchema items = new StringSchema();
        items.setEnum(List.of("x", "y", "z"));
        ArraySchema schema = new ArraySchema();
        schema.setItems(items);
        schema.setMinItems(3);
        schema.setUniqueItems(true);
        ArrayExample example = (ArrayExample) ExampleBuilder.fromSchema(schema, Map.of());
        assertThat(ExampleBuilder.exampleNode(example).toString(), is("[\"x\",\"y\",\"z\"]"));
    }

    @Test
    public void shouldCheckEmailsAsTheRegexDidButInLinearTime() {
        Pattern regex = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
        for (String value : List.of("a@b.c", "some_@a.co", "a@b.c.", "a@.b", "a@b.", "@b.c", "a@b", "a@@b.c", "a@b@c.d", "a b@c.d", "a@b.c\t", "a\013@b.c", "a.b@c", "a@bc.d.e", "a@b..c", ".@b.c", "a@b.c.d.")) {
            assertThat(value, ExampleConstraints.isEmail(value), is(regex.matcher(value).matches()));
        }
        long start = System.nanoTime();
        String failing = "a@" + "b.".repeat(50_000) + "c d";
        assertThat(ExampleConstraints.satisfiesFormat("email", failing), is(false));
        assertThat(ExampleConstraints.isEmail("a@b." + "c".repeat(400)), is(false));
        assertThat((System.nanoTime() - start) / 1_000_000, lessThan(500L));
    }

    @Test
    public void shouldRejectAnEmailLocalPartLongerThan64Characters() {
        assertThat(ExampleConstraints.isEmail("a".repeat(64) + "@b.co"), is(true));
        assertThat(ExampleConstraints.isEmail("a".repeat(65) + "@b.co"), is(false));
        assertThat(ExampleConstraints.satisfiesFormat("email", "a".repeat(65) + "@b.co"), is(false));
    }

    @Test
    public void shouldRejectFormatValuesLongerThanTheFormatAllows() {
        String huge = "1".repeat(100_000);
        for (String format : List.of("date", "date-time", "uuid", "ipv4", "ipv6", "hostname")) {
            assertThat(format, ExampleConstraints.satisfiesFormat(format, huge), is(false));
        }
    }
}
