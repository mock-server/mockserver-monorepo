package org.mockserver.validator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

public class SchemaProblemJsonTest {

    private final ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();

    private static final SchemaProblem TYPE = SchemaProblem.problem(SchemaProblem.Kind.TYPE, "expected an integer, found \"abc\"")
        .keyword("type").location("$.id").pointer("/id").expected("an integer").found("\"abc\"").build();

    @Test
    public void writesEveryFieldAProblemHasAndNoneItLacks() throws Exception {
        ArrayNode json = SchemaProblemJson.toJson(objectMapper, List.of(TYPE), UnaryOperator.identity());

        assertThat(json.toString(), is("[{\"kind\":\"TYPE\",\"schemaType\":\"JSON_SCHEMA\",\"keyword\":\"type\",\"location\":\"$.id\","
            + "\"pointer\":\"/id\",\"expected\":\"an integer\",\"found\":\"\\\"abc\\\"\",\"message\":\"expected an integer, found \\\"abc\\\"\"}]"));
    }

    @Test
    public void writesTheAlternativeAndHintAndXmlSchemaType() {
        SchemaProblem problem = SchemaProblem.problem(SchemaProblem.Kind.REQUIRED, "required field is missing")
            .schemaType(SchemaProblem.SchemaType.XML_SCHEMA).location("$.card").branch("alternative 1 of 2", 0).hint("add it").build();

        JsonNode json = SchemaProblemJson.toJson(objectMapper, List.of(problem), UnaryOperator.identity()).get(0);

        assertThat(json.path("schemaType").asText(), is("XML_SCHEMA"));
        assertThat(json.path("branch").asText(), is("alternative 1 of 2"));
        assertThat(json.path("hint").asText(), is("add it"));
        assertThat(json.has("found"), is(false));
        assertThat(json.has("keyword"), is(false));
    }

    @Test
    public void scrubsEveryTextField() {
        SchemaProblem problem = SchemaProblem.problem(SchemaProblem.Kind.ENUM, "expected one of \"a\", found \"SECRET\"")
            .location("$.SECRET").expected("one of \"a\"").found("\"SECRET\"").hint("SECRET hint").branch("SECRET branch", 1).build();

        JsonNode json = SchemaProblemJson.toJson(objectMapper, List.of(problem), text -> text.replace("SECRET", "***")).get(0);

        assertThat(json.toString().contains("SECRET"), is(false));
        assertThat(json.path("found").asText(), is("\"***\""));
    }

    @Test
    public void readsBackWhatItWrites() {
        SchemaProblem undecided = SchemaProblem.problem(SchemaProblem.Kind.UNDECIDED, "the schema cannot be checked").hint("correct the schema").build();
        ArrayNode json = SchemaProblemJson.toJson(objectMapper, List.of(TYPE, undecided), UnaryOperator.identity());

        List<SchemaProblem> read = SchemaProblemJson.fromJson(json);

        assertThat(read.size(), is(2));
        assertThat(read.get(0).line(), is(TYPE.line()));
        assertThat(read.get(0).getKeyword(), is("type"));
        assertThat(read.get(0).getFound(), is("\"abc\""));
        assertThat(read.get(1).getKind(), is(SchemaProblem.Kind.UNDECIDED));
        assertThat(read.get(1).line(), is(undecided.line()));
    }

    @Test
    public void readsPastAnEntryWithoutAKnownKindOrAMessage() throws Exception {
        JsonNode json = objectMapper.readTree("[{\"kind\":\"NO_SUCH_KIND\",\"message\":\"m\"},{\"kind\":\"TYPE\"},"
            + "{\"kind\":\"TYPE\",\"message\":\"m\",\"schemaType\":\"XML_SCHEMA\"},\"text\"]");

        List<SchemaProblem> read = SchemaProblemJson.fromJson(json);

        assertThat(read.size(), is(1));
        assertThat(read.get(0).getSchemaType(), is(SchemaProblem.SchemaType.XML_SCHEMA));
        assertThat(SchemaProblemJson.fromJson(null).isEmpty(), is(true));
        assertThat(SchemaProblemJson.fromJson(objectMapper.createObjectNode()).isEmpty(), is(true));
    }

    @Test
    public void addsProblemsByFieldOnlyForFieldsThatHaveThem() {
        Map<String, List<SchemaProblem>> byField = new LinkedHashMap<>();
        byField.put("headers", Collections.emptyList());
        ObjectNode result = objectMapper.createObjectNode();

        SchemaProblemJson.addTo(objectMapper, result, byField, UnaryOperator.identity());
        assertThat(result.has(SchemaProblemJson.FIELD), is(false));

        byField.put("body", List.of(TYPE));
        SchemaProblemJson.addTo(objectMapper, result, byField, UnaryOperator.identity());
        assertThat(result.path("schemaProblems").has("headers"), is(false));
        assertThat(result.path("schemaProblems").path("body").get(0).path("location").asText(), is("$.id"));
    }
}
