package org.mockserver.serialization.model;

import org.junit.Test;
import org.mockserver.model.Delay;
import org.mockserver.model.DelayDistribution;
import org.mockserver.model.HttpTemplate;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.concurrent.TimeUnit;

import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;
import static org.hamcrest.core.IsNull.notNullValue;

/**
 * @author jamesdbloom
 */
public class DelayDTOTest {

    @Test
    public void shouldReturnValuesSetInConstructor() {
        // when
        DelayDTO delay = new DelayDTO(new Delay(TimeUnit.DAYS, 5));

        // then
        assertThat(delay.getTimeUnit(), is(TimeUnit.DAYS));
        assertThat(delay.getValue(), is(5L));
        assertThat(delay.getDistribution(), is(nullValue()));
    }

    @Test
    public void shouldReturnValuesSetInSetter() {
        // when
        DelayDTO delay = new DelayDTO();
        delay.setTimeUnit(TimeUnit.DAYS);
        delay.setValue(5);

        // then
        assertThat(delay.getTimeUnit(), is(TimeUnit.DAYS));
        assertThat(delay.getValue(), is(5L));
    }

    @Test
    public void shouldHandleNullInput() {
        // when
        DelayDTO delay = new DelayDTO(null);

        // then
        assertThat(delay.getTimeUnit(), is(nullValue()));
        assertThat(delay.getValue(), is(0L));
        assertThat(delay.getDistribution(), is(nullValue()));
    }

    @Test
    public void shouldDefaultOmittedTimeUnitToMilliseconds() throws Exception {
        // when
        Delay built = ObjectMapperFactory.createObjectMapper().readValue("{\"value\": 250}", DelayDTO.class).buildObject();

        // then
        assertThat(built.getTimeUnit(), is(TimeUnit.MILLISECONDS));
        assertThat(built.getValue(), is(250L));
        assertThat(built.sampleValueMillis(), is(250L));
    }

    @Test
    public void shouldDefaultOmittedTimeUnitAndValueToNoDelay() throws Exception {
        // when
        Delay built = ObjectMapperFactory.createObjectMapper().readValue("{}", DelayDTO.class).buildObject();

        // then
        assertThat(built.getTimeUnit(), is(TimeUnit.MILLISECONDS));
        assertThat(built.getValue(), is(0L));
        assertThat(built.sampleValueMillis(), is(0L));
    }

    @Test
    public void shouldApplyMillisecondsToDistributionWithOmittedTimeUnit() throws Exception {
        // when
        Delay built = ObjectMapperFactory.createObjectMapper()
            .readValue("{\"distribution\": {\"type\": \"UNIFORM\", \"min\": 40, \"max\": 40}}", DelayDTO.class)
            .buildObject();

        // then
        assertThat(built.getTimeUnit(), is(TimeUnit.MILLISECONDS));
        assertThat(built.sampleValueMillis(), is(40L));
    }

    @Test
    public void shouldKeepExplicitTimeUnit() throws Exception {
        // when
        Delay built = ObjectMapperFactory.createObjectMapper()
            .readValue("{\"timeUnit\": \"SECONDS\", \"value\": 2}", DelayDTO.class)
            .buildObject();

        // then
        assertThat(built.getTimeUnit(), is(TimeUnit.SECONDS));
        assertThat(built.sampleValueMillis(), is(2000L));
    }

    @Test
    public void shouldReturnValuesSetInConstructorWithDistribution() {
        // when
        DelayDTO delay = new DelayDTO(Delay.uniform(TimeUnit.MILLISECONDS, 100, 500));

        // then
        assertThat(delay.getTimeUnit(), is(TimeUnit.MILLISECONDS));
        assertThat(delay.getDistribution(), is(notNullValue()));
        assertThat(delay.getDistribution().getType(), is(DelayDistribution.Type.UNIFORM));
        assertThat(delay.getDistribution().getMin(), is(100L));
        assertThat(delay.getDistribution().getMax(), is(500L));
    }

    @Test
    public void shouldBuildObjectWithDistribution() {
        // when
        DelayDTO delay = new DelayDTO(Delay.logNormal(TimeUnit.MILLISECONDS, 200, 800));
        Delay built = delay.buildObject();

        // then
        assertThat(built.getTimeUnit(), is(TimeUnit.MILLISECONDS));
        assertThat(built.getDistribution(), is(notNullValue()));
        assertThat(built.getDistribution().getType(), is(DelayDistribution.Type.LOG_NORMAL));
        assertThat(built.getDistribution().getMedian(), is(200L));
        assertThat(built.getDistribution().getP99(), is(800L));
    }

    @Test
    public void shouldBuildObjectWithoutDistribution() {
        // when
        DelayDTO delay = new DelayDTO(new Delay(TimeUnit.SECONDS, 5));
        Delay built = delay.buildObject();

        // then
        assertThat(built.getTimeUnit(), is(TimeUnit.SECONDS));
        assertThat(built.getValue(), is(5L));
        assertThat(built.getDistribution(), is(nullValue()));
    }

    @Test
    public void shouldRoundTripTemplateDelay() {
        // given
        Delay templateDelay = Delay.template(HttpTemplate.TemplateType.VELOCITY, "$request.body.length()");

        // when
        DelayDTO dto = new DelayDTO(templateDelay);

        // then
        assertThat(dto.getTemplate(), is("$request.body.length()"));
        assertThat(dto.getTemplateType(), is(HttpTemplate.TemplateType.VELOCITY));

        // and when built back
        Delay built = dto.buildObject();

        // then
        assertThat(built.hasTemplate(), is(true));
        assertThat(built.getTemplate(), is("$request.body.length()"));
        assertThat(built.getTemplateType(), is(HttpTemplate.TemplateType.VELOCITY));
    }

    @Test
    public void shouldLeaveTemplateFieldsNullForStaticDelay() {
        // when
        DelayDTO dto = new DelayDTO(new Delay(TimeUnit.SECONDS, 5));

        // then
        assertThat(dto.getTemplate(), is(nullValue()));
        assertThat(dto.getTemplateType(), is(nullValue()));
        assertThat(dto.buildObject().hasTemplate(), is(false));
    }

    @Test
    public void shouldSetTemplateViaSetter() {
        // when
        DelayDTO dto = new DelayDTO();
        dto.setTemplateType(HttpTemplate.TemplateType.MUSTACHE);
        dto.setTemplate("{{request.body}}");

        // then
        Delay built = dto.buildObject();
        assertThat(built.hasTemplate(), is(true));
        assertThat(built.getTemplate(), is("{{request.body}}"));
        assertThat(built.getTemplateType(), is(HttpTemplate.TemplateType.MUSTACHE));
    }

    @Test
    public void shouldSetDistributionViaSetter() {
        // when
        DelayDTO delay = new DelayDTO();
        delay.setTimeUnit(TimeUnit.MILLISECONDS);
        DelayDistributionDTO distributionDTO = new DelayDistributionDTO();
        distributionDTO.setType(DelayDistribution.Type.GAUSSIAN);
        distributionDTO.setMean(200L);
        distributionDTO.setStdDev(50L);
        delay.setDistribution(distributionDTO);

        // then
        Delay built = delay.buildObject();
        assertThat(built.getDistribution(), is(notNullValue()));
        assertThat(built.getDistribution().getType(), is(DelayDistribution.Type.GAUSSIAN));
        assertThat(built.getDistribution().getMean(), is(200L));
        assertThat(built.getDistribution().getStdDev(), is(50L));
    }
}
