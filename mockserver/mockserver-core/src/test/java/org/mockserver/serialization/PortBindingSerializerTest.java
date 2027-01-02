package org.mockserver.serialization;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.ExpectedException;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.PortBinding;

import java.io.IOException;
import java.util.Arrays;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.*;
import static org.mockito.MockitoAnnotations.openMocks;
import static org.mockserver.model.PortBinding.portBinding;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * @author jamesdbloom
 */
public class PortBindingSerializerTest {

    private final PortBinding fullPortBinding = new PortBinding().setPorts(Arrays.asList(1, 2, 3, 4, 5));

    @Rule
    public final ExpectedException thrown = ExpectedException.none();
    @Mock
    private ObjectMapper objectMapper;
    @Mock
    private ObjectWriter objectWriter;
    @InjectMocks
    private PortBindingSerializer portBindingSerializer;

    @Before
    public void setupTestFixture() {
        portBindingSerializer = spy(new PortBindingSerializer(new MockServerLogger()));

        openMocks(this);
    }

    @Test
    public void deserialize() {
        // when
        PortBinding portBinding = portBindingSerializer.deserialize("{\"ports\": [1, 2, 3, 4, 5]}");

        // then
        assertThat(portBinding, is(fullPortBinding));
    }

    @Test
    public void deserializeRefusesAnUnknownFieldNamingTheClosest() {
        // then
        thrown.expect(org.mockserver.error.MockServerErrorException.class);
        thrown.expectMessage("did you mean \"ports\"?");

        // when
        portBindingSerializer.deserialize("{\"port\": [1]}");
    }

    @Test
    public void deserializeRefusesABodyThatIsNotJson() {
        // then
        thrown.expect(org.mockserver.error.MockServerErrorException.class);
        thrown.expectMessage(org.hamcrest.Matchers.startsWith("not valid JSON at line 1, column 1"));

        // when
        portBindingSerializer.deserialize("requestBytes");
    }

    @Test
    public void serialize() throws IOException {
        // when
        portBindingSerializer.serialize(fullPortBinding);

        // then
        verify(objectWriter).writeValueAsString(fullPortBinding);
    }

    @Test
    public void serializeObjectHandlesException() throws IOException {
        // given
        thrown.expect(RuntimeException.class);
        thrown.expectMessage(containsString("Exception while serializing portBinding to JSON with value"));
        // and
        when(objectWriter.writeValueAsString(any(PortBinding.class))).thenThrow(new RuntimeException("TEST EXCEPTION"));

        // when
        portBindingSerializer.serialize(portBinding());
    }
}
