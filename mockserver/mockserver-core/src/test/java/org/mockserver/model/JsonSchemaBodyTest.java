package org.mockserver.model;

import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.JsonSchemaBody.jsonSchemaFromResource;

public class JsonSchemaBodyTest {

    @Test
    public void shouldReturnValuesSetInConstructor() {
        // when
        JsonSchemaBody jsonSchemaBody = new JsonSchemaBody("some_body");

        // then
        assertThat(jsonSchemaBody.getValue(), is("some_body"));
        assertThat(jsonSchemaBody.getType(), is(Body.Type.JSON_SCHEMA));
    }

    @Test
    public void shouldReturnValueSetInStaticConstructor() {
        // when
        JsonSchemaBody jsonSchemaBody = jsonSchema("some_body");

        // then
        assertThat(jsonSchemaBody.getValue(), is("some_body"));
        assertThat(jsonSchemaBody.getType(), is(Body.Type.JSON_SCHEMA));
    }

    @Test
    public void shouldIncludeParameterStylesInEqualsAndHashCode() {
        JsonSchemaBody pipe = jsonSchema("{\"type\":\"object\"}").withParameterStyles(Collections.singletonMap("a", ParameterStyle.PIPE_DELIMITED));
        JsonSchemaBody samePipe = jsonSchema("{\"type\":\"object\"}").withParameterStyles(new HashMap<>(Collections.singletonMap("a", ParameterStyle.PIPE_DELIMITED)));
        JsonSchemaBody space = jsonSchema("{\"type\":\"object\"}").withParameterStyles(Collections.singletonMap("a", ParameterStyle.SPACE_DELIMITED));
        JsonSchemaBody none = jsonSchema("{\"type\":\"object\"}");

        assertThat(samePipe, is(pipe));
        assertThat(samePipe.hashCode(), is(pipe.hashCode()));
        assertThat(pipe.equals(space), is(false));
        assertThat(pipe.hashCode() == space.hashCode(), is(false));
        assertThat(pipe.equals(none), is(false));
    }

    @Test
    public void shouldRecomputeHashCodeWhenParameterStylesChange() {
        JsonSchemaBody body = jsonSchema("{\"type\":\"object\"}");
        int before = body.hashCode();

        body.withParameterStyles(Collections.singletonMap("a", ParameterStyle.PIPE_DELIMITED));

        assertThat(body.hashCode() == before, is(false));
    }

    @Test
    public void shouldLoadSchemaFromClasspath() {
        // when
        JsonSchemaBody jsonSchemaBody = jsonSchemaFromResource("org/mockserver/model/testJsonSchema.json");

        // then
        assertThat(jsonSchemaBody.getValue(), is("{" + NEW_LINE +
                "  \"type\": \"object\"," + NEW_LINE +
                "  \"properties\": {" + NEW_LINE +
                "    \"someField\": {" + NEW_LINE +
                "      \"type\": \"string\"" + NEW_LINE +
                "    }" + NEW_LINE +
                "  }," + NEW_LINE +
                "  \"required\": [\"someField\"]" + NEW_LINE +
                "}"));
    }

}