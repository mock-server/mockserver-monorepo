package org.mockserver.openapi.examples;

import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import net.datafaker.shaded.curiousoddman.rgxgen.RgxGen;
import org.junit.Test;
import org.mockserver.openapi.examples.models.ArrayExample;
import org.mockserver.openapi.examples.models.Example;
import org.mockserver.openapi.examples.models.ObjectExample;
import org.mockserver.openapi.examples.models.StringExample;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.Assert.assertThrows;

/**
 * The boundaries of {@link GenerationBudget}: exactly at a limit generates, one past it throws
 * {@link GeneratedExampleTooLargeException}.
 */
@SuppressWarnings({"rawtypes", "unchecked"})
public class GenerationBudgetTest {

    private static GenerationOptions limits(long maxNodes, long maxCharacters) {
        return new GenerationOptions(null, null, false, maxNodes, maxCharacters);
    }

    private static ObjectSchema objectOf(Map<String, Schema> properties) {
        ObjectSchema schema = new ObjectSchema();
        schema.setProperties(properties);
        return schema;
    }

    @Test(timeout = 10_000)
    public void shouldCountEveryGeneratedValueAsANode() {
        // an object and its three integer properties: four values
        Map<String, Schema> properties = new LinkedHashMap<>();
        properties.put("a", new IntegerSchema());
        properties.put("b", new IntegerSchema());
        properties.put("c", new IntegerSchema());
        ObjectSchema schema = objectOf(properties);

        assertThat(ExampleBuilder.fromSchema(schema, null, limits(4, 100)), notNullValue());
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleBuilder.fromSchema(schema, null, limits(3, 100)));
        assertThat(tooLarge.getMessage(), is("generated example would be too large, it exceeds the limit of 3 values"));
    }

    @Test(timeout = 10_000)
    public void shouldCountOnlyTheEnumMemberThatReplacesAGeneratedValue() throws Exception {
        // each generated {a,b,c} is replaced by the member {"k":1}: 7 values and 27 characters (names 6, member JSON 3 x 7)
        Map<String, Schema> properties = new LinkedHashMap<>();
        for (String name : List.of("p1", "p2", "p3")) {
            Map<String, Schema> generated = new LinkedHashMap<>();
            generated.put("a", new IntegerSchema());
            generated.put("b", new IntegerSchema());
            generated.put("c", new IntegerSchema());
            ObjectSchema property = objectOf(generated);
            property.setEnum(List.of(new com.fasterxml.jackson.databind.ObjectMapper().readTree("{\"k\":1}")));
            properties.put(name, property);
        }
        ObjectSchema schema = objectOf(properties);

        assertThat(ExampleBuilder.fromSchema(schema, null, limits(7, 27)), notNullValue());
        assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleBuilder.fromSchema(schema, null, limits(6, 27)));
        assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleBuilder.fromSchema(schema, null, limits(7, 26)));
    }

    @Test(timeout = 10_000)
    public void shouldCountPropertyNamesAndStringValuesAsCharacters() {
        // "ab" (2) + "xyz" (3) = 5 characters
        StringSchema value = new StringSchema();
        value.setDefault("xyz");
        Map<String, Schema> properties = new LinkedHashMap<>();
        properties.put("ab", value);
        ObjectSchema schema = objectOf(properties);

        Example example = ExampleBuilder.fromSchema(schema, null, limits(10, 5));
        assertThat(((StringExample) ((ObjectExample) example).getValues().get("ab")).getValue(), is("xyz"));
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleBuilder.fromSchema(schema, null, limits(10, 4)));
        assertThat(tooLarge.getMessage(), is("generated example would be too large, it exceeds the limit of 4 characters"));
    }

    @Test(timeout = 10_000)
    public void shouldChargeAnAuthorExampleOnlyWhenItsSchemaIsReused() {
        // three items share one schema: the example as written is free, each reuse costs its 3 characters
        StringSchema item = new StringSchema();
        item.setExample("xyz");
        ArraySchema schema = new ArraySchema();
        schema.setItems(item);
        schema.setMinItems(3);

        assertThat(((ArrayExample) ExampleBuilder.fromSchema(schema, null, limits(10, 6))).getItems().size(), is(3));
        assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleBuilder.fromSchema(schema, null, limits(10, 5)));
    }

    @Test(timeout = 10_000)
    public void shouldCountFieldOverrideValuesAsCharacters() {
        Map<String, Schema> properties = new LinkedHashMap<>();
        properties.put("id", new StringSchema());
        ObjectSchema schema = objectOf(properties);
        GenerationOptions fits = new GenerationOptions(null, Map.of("id", "12345678"), false, 10, 10);
        GenerationOptions tooSmall = new GenerationOptions(null, Map.of("id", "12345678"), false, 10, 9);

        assertThat(ExampleBuilder.fromSchema(schema, null, fits), notNullValue());
        assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleBuilder.fromSchema(schema, null, tooSmall));
    }

    @Test(timeout = 10_000)
    public void shouldBuildAMinLengthStringThatExactlyFillsTheBudgetAndRejectOneThatDoesNot() {
        StringSchema schema = new StringSchema();
        schema.setMinLength(50);
        schema.setMaxLength(50);

        Example exact = ExampleBuilder.fromSchema(schema, null, new GenerationOptions(1L, null, true, 10, 50));
        assertThat(((StringExample) exact).getValue().length(), is(50));
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleBuilder.fromSchema(schema, null, new GenerationOptions(1L, null, true, 10, 49)));
        assertThat(tooLarge.getMessage(), is("generated example would be too large, a minLength of 50 exceeds the remaining limit of 49 characters"));
    }

    @Test(timeout = 10_000)
    public void shouldClampAMaxLengthToTheRemainingBudget() {
        StringSchema schema = new StringSchema();
        schema.setMaxLength(Integer.MAX_VALUE);

        for (long seed = 0; seed < 20; seed++) {
            Example example = ExampleBuilder.fromSchema(schema, null, new GenerationOptions(seed, null, true, 10, 30));
            assertThat(((StringExample) example).getValue().length(), lessThanOrEqualTo(30));
        }
    }

    @Test(timeout = 10_000)
    public void shouldGenerateAPatternWhoseLongestMatchFitsAndRejectOneThatDoesNot() {
        SampleDataGenerator generator = new SampleDataGenerator(3L);

        assertThat(generator.regexify("a{10}", 10), is("aaaaaaaaaa"));
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> generator.regexify("a{10}", 9));
        assertThat(tooLarge.getMessage(), is("generated example would be too large, the pattern \"a{10}\" can generate up to 10 characters, which exceeds the remaining limit of 9 characters"));
    }

    @Test(timeout = 10_000)
    public void shouldBoundUnboundedRepetitionByRgxGensRepetitionCap() {
        SampleDataGenerator generator = new SampleDataGenerator(3L);

        // RgxGen repeats *, + and {n,} at most 100 times (or n when larger)
        assertThat(generator.regexify("a*", 100), notNullValue());
        assertThrows(GeneratedExampleTooLargeException.class, () -> generator.regexify("a*", 99));
        assertThat(generator.regexify("a{150,}", 150), notNullValue());
        assertThrows(GeneratedExampleTooLargeException.class, () -> generator.regexify("a{150,}", 149));
    }

    @Test(timeout = 30_000)
    public void shouldNeverGenerateAPatternLongerThanItsBound() {
        List<String> patterns = List.of(
            "[A-Z]{3}-\\d{4}", "^\\d{3}-\\d{2}-\\d{4}$", "^[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}$", "(ab|cd)*e+",
            "([a-z]{3})\\1", "(?:x|yz){2,5}", ".*", "[^abc]{4}", "\\w+\\s\\d*", "(?!abc)[a-z]{3}", "a(?=b)b",
            "\\Qa.b*c\\E", "(a|b|cc|ddd){1,3}(e+)\\2", "^(\\+\\d{1,3})?\\d{10}$", "((a|bb)\\2){1,4}", "(x{2,3}|y)+\\1?"
        );
        for (String pattern : patterns) {
            long bound = RegexLengthBound.maxLength(RgxGen.parse(pattern));
            assertThat(pattern, bound, lessThan(RegexLengthBound.UNBOUNDED));
            for (long seed = 0; seed < 200; seed++) {
                String generated = new SampleDataGenerator(seed).regexify(pattern, bound);
                assertThat(pattern + " with seed " + seed, (long) generated.length(), lessThanOrEqualTo(bound));
            }
        }
    }

    @Test(timeout = 10_000)
    public void shouldGenerateTheSameValueAsDatafakerRegexify() {
        for (long seed = 0; seed < 50; seed++) {
            String viaDatafaker = new net.datafaker.Faker(new java.util.Random(seed)).regexify("(ab|cd){1,4}-[A-Z]{2,6}\\d*");
            String viaGenerator = new SampleDataGenerator(seed).regexify("(ab|cd){1,4}-[A-Z]{2,6}\\d*");
            assertThat(viaGenerator, is(viaDatafaker));
        }
    }

    @Test(timeout = 10_000)
    public void shouldNotGenerateASelfReferencingBackReference() {
        // the group's value grows with each repetition, so its length has no bound
        SampleDataGenerator generator = new SampleDataGenerator(3L);
        try {
            assertThat(generator.regexify("^(\\1\\1a)*$", 1_000_000), anyOf(nullValue(), is("")));
        } catch (GeneratedExampleTooLargeException tooLarge) {
            assertThat(tooLarge.getMessage(), containsString("an unbounded number of characters"));
        }
    }

    @Test(timeout = 10_000)
    public void shouldChargeEveryReuseOfASharedReferenceExample() {
        // Ln = {a: $ref Ln+1, b: $ref Ln+1}: the second $ref reuses the cached example, so 30 levels
        // generate only ~60 values but would serialise 2^30 leaves
        Map<String, Schema> definitions = new HashMap<>();
        for (int level = 0; level < 30; level++) {
            Map<String, Schema> properties = new LinkedHashMap<>();
            properties.put("a", new Schema().$ref("#/components/schemas/L" + (level + 1)));
            properties.put("b", new Schema().$ref("#/components/schemas/L" + (level + 1)));
            definitions.put("L" + level, objectOf(properties));
        }
        definitions.put("L30", new IntegerSchema());
        Schema root = new Schema().$ref("#/components/schemas/L0");

        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleBuilder.fromSchema(root, definitions));
        assertThat(tooLarge.getMessage(), containsString("values"));
    }

    @Test(timeout = 10_000)
    public void shouldGiveEveryRunItsOwnBudget() {
        StringSchema value = new StringSchema();
        value.setExample("123456");
        Map<String, Schema> properties = new LinkedHashMap<>();
        properties.put("ab", value);
        ObjectSchema schema = objectOf(properties);
        // each run needs 8 of the 10 characters, so a shared budget would fail the second run
        GenerationOptions options = limits(10, 10);

        assertThat(ExampleBuilder.fromSchema(schema, null, options), notNullValue());
        assertThat(ExampleBuilder.fromSchema(schema, null, options), notNullValue());
        assertThat(options.getBudget(), nullValue());
    }

    @Test
    public void shouldRejectInvalidLimits() {
        assertThrows(IllegalArgumentException.class, () -> limits(0, 10));
        assertThrows(IllegalArgumentException.class, () -> limits(10, -1));
    }

    @Test(timeout = 10_000)
    public void shouldChargeEveryRunOfAnImportToOneTotal() {
        // each run emits "xyz" (3 characters): three runs fit a total of 9, the fourth exceeds it
        StringSchema schema = new StringSchema();
        schema.setDefault("xyz");
        GenerationOptions importOptions = GenerationOptions.forImport(limits(10, 3), 100, 9);

        for (int run = 0; run < 3; run++) {
            assertThat(((StringExample) ExampleBuilder.fromSchema(schema, null, importOptions)).getValue(), is("xyz"));
        }
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleBuilder.fromSchema(schema, null, importOptions));
        assertThat(tooLarge.getMessage(), is("generated examples would be too large, together they exceed the limit of 9 characters for one request or initializer file"));
        assertThat(tooLarge.isImportTotalExceeded(), is(true));
    }

    @Test(timeout = 10_000)
    public void shouldCountImportValuesAcrossRuns() {
        GenerationOptions importOptions = GenerationOptions.forImport(limits(10, 100), 2, 100);

        ExampleBuilder.fromSchema(new IntegerSchema(), null, importOptions);
        ExampleBuilder.fromSchema(new IntegerSchema(), null, importOptions);
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleBuilder.fromSchema(new IntegerSchema(), null, importOptions));
        assertThat(tooLarge.getMessage(), is("generated examples would be too large, together they exceed the limit of 2 values for one request or initializer file"));
    }

    @Test(timeout = 10_000)
    public void shouldReportAPerRunLimitInsideAnImportAsThatRunsOwn() {
        StringSchema schema = new StringSchema();
        schema.setDefault("xyz");

        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleBuilder.fromSchema(schema, null, GenerationOptions.forImport(limits(10, 2), null, null)));
        assertThat(tooLarge.isImportTotalExceeded(), is(false));
    }

    @Test(timeout = 10_000)
    public void shouldNotLetTheImportTotalChangeAGeneratedValue() {
        // a run's string length is clamped by its own limit only, so earlier runs cannot change later values
        StringSchema schema = new StringSchema();
        schema.setMaxLength(40);
        GenerationOptions importOptions = GenerationOptions.forImport(new GenerationOptions(3L, null, true, 10, 1_000), 100, 1_000);

        String alone = ((StringExample) ExampleBuilder.fromSchema(schema, null, new GenerationOptions(3L, null, true, 10, 1_000))).getValue();
        ExampleBuilder.fromSchema(schema, null, importOptions);
        assertThat(((StringExample) ExampleBuilder.fromSchema(schema, null, importOptions)).getValue(), is(alone));
    }

    @Test(timeout = 10_000)
    public void shouldCountXmlNamesNamespacesAndPrefixesAsCharacters() {
        // xml name "ab" (2) + namespace "urn:x" (5) + prefix "p" (1) + the value 7 is not a string: 8 characters
        IntegerSchema schema = new IntegerSchema();
        io.swagger.v3.oas.models.media.XML xml = new io.swagger.v3.oas.models.media.XML();
        xml.setName("ab");
        xml.setNamespace("urn:x");
        xml.setPrefix("p");
        schema.setXml(xml);

        assertThat(ExampleBuilder.fromSchema(schema, null, limits(10, 8)), notNullValue());
        assertThrows(GeneratedExampleTooLargeException.class, () -> ExampleBuilder.fromSchema(schema, null, limits(10, 7)));
    }

    @Test
    public void shouldDefaultToTheDocumentedLimits() {
        GenerationBudget budget = GenerationOptions.forRun(null).getBudget();

        assertThat(budget.getMaxNodes(), is(100_000L));
        assertThat(budget.getMaxCharacters(), is(1_000_000L));
        assertThat(GenerationOptions.forRun(new GenerationOptions(5L, null)).getBudget().getMaxNodes(), is(GenerationBudget.DEFAULT_MAX_NODES));
        assertThat(GenerationBudget.DEFAULT_MAX_IMPORT_NODES, is(2_000_000L));
        assertThat(GenerationBudget.DEFAULT_MAX_IMPORT_CHARACTERS, is(20_000_000L));
    }

    @Test(timeout = 10_000)
    public void shouldCountSeveralNodesAtOnceUpToTheLimit() {
        GenerationBudget budget = GenerationOptions.forRun(limits(10, 100)).getBudget();

        budget.countNodes(4);
        budget.countNodes(6);

        assertThat(budget.getNodes(), is(10L));
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> budget.countNodes(1));
        assertThat(tooLarge.getMessage(), is("generated example would be too large, it exceeds the limit of 10 values"));
        assertThrows(IllegalArgumentException.class, () -> GenerationOptions.forRun(limits(10, 100)).getBudget().countNodes(-1));
    }
}
