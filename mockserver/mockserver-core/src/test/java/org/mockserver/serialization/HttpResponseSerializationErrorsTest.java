package org.mockserver.serialization;

import com.fasterxml.jackson.databind.ObjectWriter;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.ExpectedException;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpResponse;
import org.mockserver.serialization.model.HttpResponseDTO;

import java.io.IOException;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertThrows;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.openMocks;

/**
 * @author jamesdbloom
 */
public class HttpResponseSerializationErrorsTest {

    @Rule
    public final ExpectedException thrown = ExpectedException.none();
    @Mock
    private ObjectWriter objectWriter;
    @InjectMocks
    private HttpResponseSerializer httpResponseSerializer;

    @Before
    public void setupTestFixture() {
        httpResponseSerializer = spy(new HttpResponseSerializer(new MockServerLogger()));

        openMocks(this);
    }

    @Test
    public void shouldHandleExceptionWhileSerializingObject() throws IOException {
        // given
        thrown.expect(RuntimeException.class);
        thrown.expectMessage("Exception while serializing httpResponse to JSON with value { }");
        // and
        when(objectWriter.writeValueAsString(any(HttpResponseDTO.class))).thenThrow(new RuntimeException("TEST EXCEPTION"));

        // when
        httpResponseSerializer.serialize(new HttpResponse());
    }

    @Test
    public void shouldHandleExceptionWhileSerializingArray() throws IOException {
        // given
        thrown.expect(RuntimeException.class);
        thrown.expectMessage("Exception while serializing HttpResponse to JSON (1 value)");
        // and
        when(objectWriter.writeValueAsString(any(HttpResponseDTO[].class))).thenThrow(new RuntimeException("TEST EXCEPTION"));

        // when
        httpResponseSerializer.serialize(new HttpResponse[]{new HttpResponse()});
    }

    @Test
    @SuppressWarnings("RedundantArrayCreation")
    public void shouldHandleNullAndEmptyWhileSerializingArray() {
        // when
        assertThat( httpResponseSerializer.serialize(new HttpResponse[]{}), is("[]"));
        assertThat( httpResponseSerializer.serialize((HttpResponse[]) null), is("[]"));
    }

    @Test
    public void shouldHandleExceptionWhileDeserializingObject() {
        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () -> httpResponseSerializer.deserialize("responseBytes"));

        // where it stops being JSON, with no copy of the document
        assertThat(refused.getError().getKind(), is(ErrorKind.MALFORMED_JSON));
        assertThat(refused.getMessage(), startsWith("not valid JSON at line 1, column 1"));
        assertThat(refused.getMessage(), not(containsString("for:")));
        assertThat(refused.getMessage(), not(containsString("schema validation errors")));
        assertThat(refused.getMessage(), containsString("found an unquoted word of 13 characters"));
        assertThat(refused.getMessage(), not(containsString("responseBytes")));
    }

    @Test
    public void shouldHandleExceptionWhileDeserializingArray() {
        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () -> httpResponseSerializer.deserializeArray("responseBytes"));

        assertThat(refused.getError().getKind(), is(ErrorKind.MALFORMED_JSON));
        assertThat(refused.getMessage(), startsWith("not valid JSON at line 1, column "));
        assertThat(refused.getMessage(), not(containsString("com.fasterxml")));
        assertThat(refused.getMessage(), not(containsString("JsonParseException")));
    }

    @Test
    public void shouldLocateAnEntrysProblemInTheArray() {
        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () -> httpResponseSerializer.deserializeArray("[{\"statusCode\": 200}, {\"statusCode\": \"many\"}]"));

        assertThat(refused.getMessage(), startsWith(HttpResponseSerializer.INCORRECT_FORMAT + ": $[1].statusCode: "));
        assertThat(refused.getError().getProblems().get(0).getLocation(), is("$[1].statusCode"));
    }

    @Test
    public void shouldValidateInputForArray() {
        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () -> httpResponseSerializer.deserializeArray(""));

        assertThat(refused.getError().getKind(), is(ErrorKind.INVALID_REQUEST));
        assertThat(refused.getMessage(), startsWith(HttpResponseSerializer.INCORRECT_FORMAT + ": "));
        assertThat(refused.getMessage(), containsString("is required, but the body is empty"));
    }
}
