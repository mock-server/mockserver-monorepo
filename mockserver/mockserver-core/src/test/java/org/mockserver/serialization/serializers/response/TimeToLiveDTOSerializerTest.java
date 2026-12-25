package org.mockserver.serialization.serializers.response;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import org.junit.Test;
import org.mockserver.matchers.TimeToLive;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.model.TimeToLiveDTO;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.core.Is.is;
import static org.hamcrest.core.IsNull.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockserver.character.Character.NEW_LINE;

public class TimeToLiveDTOSerializerTest {

    private ObjectWriter objectWriter = ObjectMapperFactory.createObjectMapper(true, false);
    private ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();

    @Test
    public void shouldDeserializeExactTimesToLiveWithDTO() throws JsonProcessingException {
        long endDate = System.currentTimeMillis() + 1;
        assertThat(
            objectMapper.readValue("{" + NEW_LINE +
                "  \"timeUnit\" : \"SECONDS\"," + NEW_LINE +
                "  \"timeToLive\" : 1," + NEW_LINE +
                "  \"endDate\" : " + endDate + NEW_LINE +
                "}", TimeToLiveDTO.class).buildObject(),
            is(TimeToLive.exactly(SECONDS, 1L).setEndDate(endDate))
        );
    }

    @Test
    public void shouldDeserializeEndDateWithDTO() throws JsonProcessingException, InterruptedException {
        long endDate = System.currentTimeMillis() + 1;
        assertThat(
            objectMapper.readValue("{" + NEW_LINE +
                "  \"timeUnit\" : \"SECONDS\"," + NEW_LINE +
                "  \"timeToLive\" : 1," + NEW_LINE +
                "  \"endDate\" : " + endDate + NEW_LINE +
                "}", TimeToLiveDTO.class).buildObject().getEndDate(),
            is(endDate)
        );
    }

    @Test
    public void shouldSerializeExactTimesToLiveDTO() throws JsonProcessingException {
        assertThat(
            objectWriter.writeValueAsString(new TimeToLiveDTO(TimeToLive.exactly(SECONDS, 1L))),
            is("{" + NEW_LINE +
                "  \"timeUnit\" : \"SECONDS\"," + NEW_LINE +
                "  \"timeToLive\" : 1" + NEW_LINE +
                "}")
        );
    }

    @Test
    public void shouldIgnoreAnEndDateWithoutATimeUnit() throws JsonProcessingException {
        assertThat(objectMapper.readValue("{ \"endDate\" : 1234567890123 }", TimeToLiveDTO.class), is(nullValue()));
    }

    @Test
    public void shouldSerializeEndDateOnceItIsFixed() throws JsonProcessingException {
        TimeToLive timeToLive = TimeToLive.exactly(SECONDS, 1L).fixEndDate();
        assertThat(
            objectWriter.writeValueAsString(new TimeToLiveDTO(timeToLive)),
            is("{" + NEW_LINE +
                "  \"timeUnit\" : \"SECONDS\"," + NEW_LINE +
                "  \"timeToLive\" : 1," + NEW_LINE +
                "  \"endDate\" : " + timeToLive.getEndDate() + NEW_LINE +
                "}")
        );
    }

    @Test
    public void shouldSerializeEndDateThatWasSet() throws JsonProcessingException {
        assertThat(
            objectWriter.writeValueAsString(new TimeToLiveDTO(TimeToLive.exactly(SECONDS, 1L).setEndDate(1234567890123L))),
            is("{" + NEW_LINE +
                "  \"timeUnit\" : \"SECONDS\"," + NEW_LINE +
                "  \"timeToLive\" : 1," + NEW_LINE +
                "  \"endDate\" : 1234567890123" + NEW_LINE +
                "}")
        );
    }

    @Test
    public void shouldSerializeUnlimitedTimeToLiveDTO() throws JsonProcessingException {
        assertThat(
            objectWriter.writeValueAsString(new TimeToLiveDTO(TimeToLive.unlimited())),
            is("{" + NEW_LINE +
                "  \"unlimited\" : true" + NEW_LINE +
                "}")
        );
    }

}