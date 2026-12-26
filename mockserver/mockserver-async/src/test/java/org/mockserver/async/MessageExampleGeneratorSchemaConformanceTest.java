package org.mockserver.async;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import org.mockserver.async.asyncapi.AsyncApiMessage;
import org.mockserver.async.validation.AsyncApiSchemaValidator;

import java.util.List;
import java.util.Random;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * Every example the generator synthesizes must validate against the schema it came from. One test per keyword the
 * generator claims to honour, then a seeded property test over random satisfiable combinations of them.
 */
public class MessageExampleGeneratorSchemaConformanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DRAFT_04 = "http://json-schema.org/draft-04/schema#";

    private final MessageExampleGenerator generator = new MessageExampleGenerator();
    private final AsyncApiSchemaValidator validator = new AsyncApiSchemaValidator();

    private JsonNode synthesizeConforming(String schemaJson) throws Exception {
        return synthesizeConforming(MAPPER.readTree(schemaJson));
    }

    private JsonNode synthesizeConforming(JsonNode schema) throws Exception {
        String example = generator.generateExample(new AsyncApiMessage("m", schema, List.of(), null, null));
        AsyncApiSchemaValidator.ValidationResult result = validator.validate(example, schema);
        assertThat("example " + example + " must conform to " + schema + ": " + result.getErrors(), result.isValid(), is(true));
        return MAPPER.readTree(example);
    }

    // ---- one schema per keyword ----

    @Test
    public void shouldHonourIntegerMaximum() throws Exception {
        assertThat(synthesizeConforming("{\"type\":\"integer\",\"maximum\":-5}").asLong(), is(-5L));
    }

    @Test
    public void shouldHonourNumericExclusiveMaximum() throws Exception {
        assertThat(synthesizeConforming("{\"type\":\"number\",\"exclusiveMaximum\":0}").asDouble(), is(lessThan(0.0)));
        assertThat(synthesizeConforming("{\"type\":\"integer\",\"exclusiveMaximum\":0}").asLong(), is(-1L));
    }

    @Test
    public void shouldHonourDraft04BooleanExclusiveMaximum() throws Exception {
        assertThat(synthesizeConforming("{\"$schema\":\"" + DRAFT_04 + "\",\"type\":\"integer\",\"maximum\":0,\"exclusiveMaximum\":true}").asLong(),
            is(-1L));
    }

    @Test
    public void shouldHonourMinimumAndMaximumTogether() throws Exception {
        assertThat(synthesizeConforming("{\"type\":\"number\",\"exclusiveMinimum\":1,\"maximum\":1.05}").asDouble(),
            is(both(greaterThan(1.0)).and(lessThanOrEqualTo(1.05))));
    }

    @Test
    public void shouldNotLetASmallerExclusiveMinimumOverrideALargerMinimum() throws Exception {
        assertThat(synthesizeConforming("{\"type\":\"integer\",\"minimum\":10,\"exclusiveMinimum\":5}").asLong(), is(10L));
        assertThat(synthesizeConforming("{\"type\":\"number\",\"minimum\":10,\"exclusiveMinimum\":5}").asDouble(), is(10.0));
    }

    @Test
    public void shouldRoundAFractionalIntegerMinimumUp() throws Exception {
        assertThat(synthesizeConforming("{\"type\":\"integer\",\"minimum\":1.5}").asLong(), is(2L));
        assertThat(synthesizeConforming("{\"type\":\"integer\",\"maximum\":-1.5}").asLong(), is(-2L));
    }

    @Test
    public void shouldHonourMaxLength() throws Exception {
        assertThat(synthesizeConforming("{\"type\":\"string\",\"maxLength\":3}").asText().length(), is(lessThanOrEqualTo(3)));
        assertThat(synthesizeConforming("{\"type\":\"string\",\"maxLength\":0}").asText(), is(""));
    }

    @Test
    public void shouldHonourMinLengthWithAFormat() throws Exception {
        assertThat(synthesizeConforming("{\"type\":\"string\",\"format\":\"uuid\",\"minLength\":36,\"maxLength\":36}").asText(),
            is("00000000-0000-0000-0000-000000000000"));
    }

    @Test
    public void shouldHonourMaxItems() throws Exception {
        assertThat(synthesizeConforming("{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"maxItems\":0}").size(), is(0));
        assertThat(synthesizeConforming("{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"minItems\":2,\"maxItems\":3}").size(), is(2));
    }

    @Test
    public void shouldUseThePatternHintFittedToTheLengthBounds() throws Exception {
        assertThat(synthesizeConforming("{\"type\":\"string\",\"pattern\":\"^\\\\d+$\"}").asText(), is("12345"));
        assertThat(synthesizeConforming("{\"type\":\"string\",\"pattern\":\".+@.+\"}").asText(), is("user@example.com"));
        assertThat(synthesizeConforming("{\"type\":\"string\",\"pattern\":\"^\\\\d+$\",\"maxLength\":3}").asText(), is("123"));
        assertThat(synthesizeConforming("{\"type\":\"string\",\"minLength\":3,\"maxLength\":5,\"pattern\":\"^[a-z]+$\"}").asText(),
            is("strin"));
    }

    @Test
    public void shouldNotRunThePatternSoAHintItRejectsIsKept() throws Exception {
        // load-time validation reports the mismatch; the generator does not try other candidates against the pattern
        String example = generator.generateExample(new AsyncApiMessage("m",
            MAPPER.readTree("{\"type\":\"string\",\"pattern\":\"^\\\\d$\"}"), List.of(), null, null));
        assertThat(example, is("\"12345\""));
    }

    // ---- property test ----

    @Test
    public void shouldConformForRandomCombinationsOfHonouredKeywords() throws Exception {
        Random random = new Random(20261225L);
        for (int i = 0; i < 1500; i++) {
            synthesizeConforming(randomSchema(random, 0));
        }
    }

    // patterns the unchecked hint satisfies; the generator does not run patterns, so others are not honoured
    private static final String[] PATTERNS = {"^\\d+$", "@", ".+@.+", "^[a-z]+$", "^[0-9]", "s"};
    private static final String[] FORMATS = {"date-time", "date", "email", "uri", "uuid", "ipv4", "ipv6"};

    private ObjectNode randomSchema(Random random, int depth) {
        ObjectNode schema = MAPPER.createObjectNode();
        int kind = depth >= 3 ? random.nextInt(4) : random.nextInt(6);
        switch (kind) {
            case 0:
                numeric(schema.put("type", "integer"), random, true);
                break;
            case 1:
                numeric(schema.put("type", "number"), random, false);
                break;
            case 2:
                string(schema.put("type", "string"), random);
                break;
            case 3:
                schema.put("type", random.nextBoolean() ? "boolean" : "null");
                break;
            case 4: {
                schema.put("type", "array").set("items", randomSchema(random, depth + 1));
                int min = random.nextInt(4);
                if (random.nextBoolean()) {
                    schema.put("minItems", min);
                }
                if (random.nextBoolean()) {
                    schema.put("maxItems", min + random.nextInt(3));
                }
                break;
            }
            default: {
                ObjectNode properties = schema.put("type", "object").putObject("properties");
                ArrayNode required = MAPPER.createArrayNode();
                int count = random.nextInt(4);
                for (int p = 0; p < count; p++) {
                    properties.set("p" + p, randomSchema(random, depth + 1));
                    if (random.nextBoolean()) {
                        required.add("p" + p);
                    }
                }
                if (required.size() > 0) {
                    schema.set("required", required);
                }
            }
        }
        return schema;
    }

    private static void numeric(ObjectNode schema, Random random, boolean integer) {
        double lower = random.nextInt(200) - 100 + (random.nextBoolean() ? 0 : random.nextInt(10) / 10.0);
        // at least 2 apart, so an integer lies strictly between two exclusive bounds
        double upper = lower + 2 + random.nextInt(50) + (random.nextBoolean() ? 0 : random.nextInt(10) / 10.0);
        if (random.nextBoolean()) {
            if (random.nextBoolean()) {
                schema.put("minimum", lower);
            } else {
                schema.put("exclusiveMinimum", lower);
            }
            if (random.nextInt(3) == 0) {
                // a second, looser lower bound must not replace the tighter one
                schema.put(schema.has("minimum") ? "exclusiveMinimum" : "minimum", lower - random.nextInt(20));
            }
        }
        if (random.nextBoolean()) {
            schema.put(random.nextBoolean() ? "maximum" : "exclusiveMaximum", upper);
        }
        if (integer && !schema.has("minimum") && !schema.has("exclusiveMinimum") && random.nextBoolean()) {
            schema.put("maximum", -random.nextInt(5) - 0.5);
            schema.remove("exclusiveMaximum");
        }
    }

    private static void string(ObjectNode schema, Random random) {
        switch (random.nextInt(4)) {
            case 0:
                schema.put("pattern", PATTERNS[random.nextInt(PATTERNS.length)]);
                break;
            case 1:
                schema.put("format", FORMATS[random.nextInt(FORMATS.length)]);
                break;
            default:
                int min = random.nextInt(12);
                if (random.nextBoolean()) {
                    schema.put("minLength", min);
                }
                if (random.nextBoolean()) {
                    schema.put("maxLength", min + random.nextInt(4));
                }
        }
    }
}
