package org.mockserver.openapi.examples;

import com.fasterxml.jackson.databind.ObjectWriter;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import org.junit.Test;
import org.mockserver.openapi.examples.models.Example;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;

/**
 * With realistic values off, a {@code pattern} or {@code time} value must depend only on the schema and the seed, not
 * on what else the JVM generated before or alongside it.
 */
public class ExampleBuilderDeterminismTest {

    private static final ObjectWriter WRITER = ObjectMapperFactory.createObjectMapper(new JsonNodeExampleSerializer()).writer();
    private static final String CODE_PATTERN = "^[A-Z]{3}-[0-9]{4}$";

    private static Schema<?> schema() {
        return new ObjectSchema()
            .addProperty("code", new StringSchema().pattern(CODE_PATTERN))
            .addProperty("reference", new StringSchema().pattern("^[A-Z]{12}$"))
            .addProperty("start", new StringSchema().format("time"));
    }

    private static String generate(Long seed) {
        Example example = ExampleBuilder.fromSchema(schema(), new HashMap<>(), new GenerationOptions(seed, null, false), ExampleBuilder.Direction.UNSPECIFIED, null);
        try {
            return WRITER.writeValueAsString(example);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    public void shouldGenerateTheSamePatternAndTimeValuesOnEveryRun() {
        String first = generate(null);

        assertThat(generate(null), is(first));
        assertThat(generate(null), is(first));
        assertThat(first, matchesPattern(".*\"code\":\"[A-Z]{3}-[0-9]{4}\".*"));
    }

    @Test
    public void shouldUseTheHistoricFixedSeedWhenNoSeedIsGiven() {
        assertThat(generate(null), is(generate(42L)));
    }

    @Test
    public void shouldHonourTheSeedWithoutRealisticValues() {
        String seven = generate(7L);

        assertThat(generate(7L), is(seven));
        assertThat(generate(987654L), is(not(seven)));
    }

    @Test
    public void shouldGiveConcurrentRunsTheirSerialResult() throws Exception {
        String serial = generate(7L);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Callable<String>> runs = new ArrayList<>();
            for (int i = 0; i < 400; i++) {
                runs.add(() -> generate(7L));
            }
            List<String> mismatches = new ArrayList<>();
            for (Future<String> run : executor.invokeAll(runs)) {
                String result = run.get(30, TimeUnit.SECONDS);
                if (!serial.equals(result)) {
                    mismatches.add(result);
                }
            }
            assertThat(mismatches, is(empty()));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void shouldGiveAReseededGeneratorTheSequenceOfANewOne() {
        SampleDataGenerator reused = new SampleDataGenerator(99L);
        reused.regexify(CODE_PATTERN);
        reused.timeString();

        reused.reseed(7L);

        SampleDataGenerator fresh = new SampleDataGenerator(7L);
        for (int i = 0; i < 5; i++) {
            assertThat(reused.regexify(CODE_PATTERN), is(fresh.regexify(CODE_PATTERN)));
            assertThat(reused.timeString(), is(fresh.timeString()));
        }
    }

    @Test
    public void shouldNotLetARunNestedOnTheSameThreadMoveTheOuterRunsValues() {
        List<String> serial = drawFourCodes(GenerationOptions.forRun(new GenerationOptions(7L, null, false)), null);
        String nestedSerial = generate(99L);

        String[] nested = new String[1];
        List<String> outer = drawFourCodes(GenerationOptions.forRun(new GenerationOptions(7L, null, false)), () -> nested[0] = generate(99L));

        assertThat(outer, is(serial));
        assertThat(nested[0], is(nestedSerial));
    }

    @Test
    public void shouldReusePooledGeneratorsReseededAndKeepAtMostTheCapacity() {
        SampleDataGeneratorPool pool = new SampleDataGeneratorPool(2);
        SampleDataGenerator first = pool.take(99L);
        first.regexify(CODE_PATTERN);
        SampleDataGenerator second = pool.take(99L);
        SampleDataGenerator third = pool.take(99L);

        pool.giveBack(first);
        pool.giveBack(second);
        pool.giveBack(third);
        assertThat(pool.size(), is(2));

        SampleDataGenerator reused = pool.take(7L);
        assertThat(reused == first || reused == second, is(true));
        assertThat(reused.regexify(CODE_PATTERN), is(new SampleDataGenerator(7L).regexify(CODE_PATTERN)));
        assertThat(pool.size(), is(1));
    }

    @Test
    public void shouldGiveATakenGeneratorToOneRunOnly() {
        SampleDataGeneratorPool pool = new SampleDataGeneratorPool(4);
        pool.giveBack(new SampleDataGenerator());

        assertThat(pool.take(1L), is(not(sameInstance(pool.take(1L)))));
    }

    private static List<String> drawFourCodes(GenerationOptions run, Runnable midRun) {
        List<String> codes = new ArrayList<>();
        try {
            codes.add(run.placeholderPatternGenerator().regexify(CODE_PATTERN));
            codes.add(run.placeholderPatternGenerator().regexify(CODE_PATTERN));
            if (midRun != null) {
                midRun.run();
            }
            codes.add(run.placeholderPatternGenerator().regexify(CODE_PATTERN));
            codes.add(run.placeholderPatternGenerator().timeString());
        } finally {
            run.endRun();
        }
        return codes;
    }
}
