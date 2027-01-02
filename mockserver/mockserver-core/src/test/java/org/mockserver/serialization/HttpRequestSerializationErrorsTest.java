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
import org.mockserver.model.HttpRequest;
import org.mockserver.serialization.model.HttpRequestDTO;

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
public class HttpRequestSerializationErrorsTest {

    @Rule
    public final ExpectedException thrown = ExpectedException.none();
    @Mock
    private ObjectWriter objectWriter;
    @InjectMocks
    private HttpRequestSerializer httpRequestSerializer;

    @Before
    public void setupTestFixture() {
        httpRequestSerializer = spy(new HttpRequestSerializer(new MockServerLogger()));

        openMocks(this);
    }

    @Test
    public void shouldHandleExceptionWhileSerializingObject() throws IOException {
        // given
        thrown.expect(RuntimeException.class);
        thrown.expectMessage("Exception while serializing HttpRequest to JSON with value { }");
        // and
        when(objectWriter.writeValueAsString(any(HttpRequestDTO.class))).thenThrow(new RuntimeException("TEST EXCEPTION"));

        // when
        httpRequestSerializer.serialize(new HttpRequest());
    }

    @Test
    public void shouldHandleExceptionWhileSerializingArray() throws IOException {
        // given
        thrown.expect(RuntimeException.class);
        thrown.expectMessage("Exception while serializing HttpRequest to JSON (1 value)");
        // and
        when(objectWriter.writeValueAsString(any(HttpRequestDTO[].class))).thenThrow(new RuntimeException("TEST EXCEPTION"));

        // when
        httpRequestSerializer.serialize(new HttpRequest[]{new HttpRequest()});
    }

    @Test
    @SuppressWarnings("RedundantArrayCreation")
    public void shouldHandleNullAndEmptyWhileSerializingArray() {
        // when
        assertThat( httpRequestSerializer.serialize(new HttpRequest[]{}), is("[]"));
        assertThat( httpRequestSerializer.serialize((HttpRequest[]) null), is("[]"));
    }

    @Test
    public void shouldHandleExceptionWhileDeserializingObject() {
        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () -> httpRequestSerializer.deserialize("requestBytes"));

        // where it stops being JSON, with no copy of the document
        assertThat(refused.getError().getKind(), is(ErrorKind.MALFORMED_JSON));
        assertThat(refused.getMessage(), startsWith("not valid JSON at line 1, column 1"));
        assertThat(refused.getMessage(), not(containsString("for:")));
        assertThat(refused.getMessage(), not(containsString("schema validation errors")));
        assertThat(refused.getMessage(), containsString("found an unquoted word of 12 characters"));
        assertThat(refused.getMessage(), not(containsString("requestBytes")));
    }

    @Test
    public void shouldHandleExceptionWhileDeserializingArray() {
        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () -> httpRequestSerializer.deserializeArray("requestBytes"));

        assertThat(refused.getError().getKind(), is(ErrorKind.MALFORMED_JSON));
        assertThat(refused.getMessage(), startsWith("not valid JSON at line 1, column "));
        assertThat(refused.getMessage(), not(containsString("com.fasterxml")));
        assertThat(refused.getMessage(), not(containsString("JsonParseException")));
    }

    @Test
    public void shouldLocateAnEntrysProblemInTheArray() {
        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () -> httpRequestSerializer.deserializeArray("[{\"path\": \"/a\"}, {\"path\": 5}]"));

        assertThat(refused.getMessage(), startsWith(HttpRequestSerializer.INCORRECT_FORMAT + ": $[1].path: "));
        assertThat(refused.getError().getProblems().get(0).getLocation(), is("$[1].path"));
    }

    @Test
    public void shouldValidateInputForArray() {
        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () -> httpRequestSerializer.deserializeArray(""));

        assertThat(refused.getError().getKind(), is(ErrorKind.INVALID_REQUEST));
        assertThat(refused.getMessage(), startsWith(HttpRequestSerializer.INCORRECT_FORMAT + ": "));
        assertThat(refused.getMessage(), containsString("is required, but the body is empty"));
    }
}
