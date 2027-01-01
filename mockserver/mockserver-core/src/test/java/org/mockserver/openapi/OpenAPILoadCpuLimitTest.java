package org.mockserver.openapi;

import io.swagger.v3.core.util.Json31;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.configuration.Configuration;
import org.mockserver.file.FileReader;
import org.mockserver.logging.MockServerLogger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongUnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * Loading a spec stops, and the spec is refused, once the load has used more CPU time on its thread than
 * maxOpenAPILoadCpuSeconds allows. A clock set for the test thread stands in for the thread's CPU clock, so nothing
 * here depends on how fast the machine is.
 */
public class OpenAPILoadCpuLimitTest {

    private static final String OUT_OF_CPU_TIME = "Unable to load API spec, loading it used more than maxOpenAPILoadCpuSeconds (";
    private static final String ID_SEARCH_CLASS = "io.swagger.v3.parser.reference.IdsTraverser";
    private static final String RESOLVER_CLASS = "io.swagger.v3.parser.util.ResolverFully";

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final MockServerLogger mockServerLogger = new MockServerLogger(OpenAPILoadCpuLimitTest.class);

    @After
    public void useTheThreadsClock() {
        OpenAPILoadCpuLimit.TEST_CLOCK.remove();
    }

    /**
     * A clock whose wall time moves a second at each read, so every sampled check reads the CPU clock, and whose CPU
     * time is what {@code cpuAtRead} gives for each read, counting from 0.
     */
    private static final class TestClock implements OpenAPILoadCpuLimit.Clock {
        private final LongUnaryOperator cpuAtRead;
        private int cpuReads;
        private long wall;

        private TestClock(LongUnaryOperator cpuAtRead) {
            this.cpuAtRead = cpuAtRead;
        }

        @Override
        public long cpuNanos() {
            return cpuAtRead.applyAsLong(cpuReads++);
        }

        @Override
        public long wallNanos() {
            wall += SECONDS.toNanos(1);
            return wall;
        }
    }

    private static TestClock useClock(LongUnaryOperator cpuAtRead) {
        TestClock clock = new TestClock(cpuAtRead);
        OpenAPILoadCpuLimit.TEST_CLOCK.set(clock);
        return clock;
    }

    /**
     * @return a clock that reads {@code seconds} more CPU time once the thread is inside a method of {@code className}
     */
    private static TestClock useClockPassingInside(String className, long seconds) {
        return useClock(read -> StackWalker.getInstance().walk(frames -> frames.anyMatch(frame -> frame.getClassName().equals(className))) ? SECONDS.toNanos(seconds) : 0);
    }

    private OpenAPIParser.LoadedSpec load(String spec, Configuration configuration) {
        try {
            return OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration);
        } finally {
            OpenAPIParser.clearCache(spec);
        }
    }

    private static String written(OpenAPIParser.LoadedSpec loaded) throws Exception {
        return Json31.mapper().writeValueAsString(loaded.openAPI()) + loaded.problems();
    }

    /**
     * An OpenAPI 3.1 spec of a {@code oneOf} of {@code width} references to documents that are not there, so resolving
     * each one searches the spec for an {@code $id} first; one schema holds an {@code $id}.
     */
    static String oneOfOfMissingDocuments(int width) {
        String alternatives = IntStream.range(0, width).mapToObj(each -> "{\"$ref\":\"missing" + each + "/x.json#/S\"}").collect(Collectors.joining(","));
        return "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"cpu\",\"version\":\"1\"},\"paths\":{\"/x\":{\"post\":{\"operationId\":\"x\",\"requestBody\":{\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/C\"}}}},\"responses\":{\"200\":{\"description\":\"ok\"}}}}},"
            + "\"components\":{\"schemas\":{\"C\":{\"oneOf\":[" + alternatives + "]},\"I\":{\"$id\":\"https://ids.example.com/i\",\"type\":\"string\"}}}}";
    }

    /**
     * {@code levels} {@code oneOf}s nested in each other, each of {@code width} references to documents that are not
     * there, beside a schema with an {@code $id}: on 9.4.1, nested 50 deep 80 wide (112 KB) takes about 13 minutes of
     * CPU to load.
     */
    public static String nestedOneOfsOfMissingDocuments(int levels, int width) {
        StringBuilder schema = new StringBuilder();
        for (int level = 0; level < levels; level++) {
            int at = level;
            schema.append("{\"oneOf\":[").append(IntStream.range(0, width).mapToObj(each -> "{\"$ref\":\"m" + at + "_" + each + "/x.json#/S\"}").collect(Collectors.joining(","))).append(",");
        }
        schema.append("{\"type\":\"string\"}").append("]}".repeat(levels));
        return "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"cpu\",\"version\":\"1\"},\"paths\":{\"/x\":{\"post\":{\"operationId\":\"x\",\"requestBody\":{\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/W\"}}}},\"responses\":{\"200\":{\"description\":\"ok\"}}}}},"
            + "\"components\":{\"schemas\":{\"W\":" + schema + ",\"I\":{\"$id\":\"https://ids.example.com/i\",\"type\":\"string\"}}}}";
    }

    private static String chainedSchemas(String openapi, int levels) {
        return OpenAPIExpansionLimitsTest.spec(openapi, "\"/chain\":{\"post\":{\"operationId\":\"chain\",\"requestBody\":{\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/L0\"}}}},\"responses\":{\"200\":{\"description\":\"ok\"}}}}", OpenAPIExpansionLimitsTest.chainedSchemas(levels, ""));
    }

    private static String swagger2ChainedSchemas(int levels) {
        String definitions = IntStream.rangeClosed(0, levels)
            .mapToObj(level -> "\"L" + level + "\":{\"type\":\"object\",\"properties\":" + (level < levels ? "{\"a\":{\"$ref\":\"#/definitions/L" + (level + 1) + "\"}}" : "{\"leaf\":{\"type\":\"string\"}}") + "}")
            .collect(Collectors.joining(","));
        return "{\"swagger\":\"2.0\",\"info\":{\"title\":\"chain\",\"version\":\"1\"},\"paths\":{\"/chain\":{\"post\":{\"operationId\":\"chain\",\"parameters\":[{\"in\":\"body\",\"name\":\"body\",\"schema\":{\"$ref\":\"#/definitions/L0\"}}],\"responses\":{\"200\":{\"description\":\"ok\"}}}}},\"definitions\":{" + definitions + "}}";
    }

    @Test
    public void shouldRefuseASpecWhoseLoadUsesMoreCpuTimeThanTheLimit() {
        // given: each read of the clock finds another second used
        useClock(read -> SECONDS.toNanos(read));
        String spec = oneOfOfMissingDocuments(50);

        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec, configuration().maxOpenAPILoadCpuSeconds(3L)));

        // then
        assertThat(exception.getMessage(), is(OUT_OF_CPU_TIME + "3) seconds of CPU time; raise maxOpenAPILoadCpuSeconds, or set it to 0 for no limit, to load it"));
        assertThat(OpenAPIParser.isCached(spec), is(false));
    }

    @Test
    public void shouldStopAnIdSearchPartWayThroughOnceTheLoadIsOutOfCpuTime() {
        // given: CPU time passes the limit only while swagger-parser's $id search runs, so only a check inside it sees it
        useClockPassingInside(ID_SEARCH_CLASS, 60);

        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(oneOfOfMissingDocuments(50), configuration().maxOpenAPILoadCpuSeconds(30L)));

        // then
        assertThat(exception.getMessage(), startsWith(OUT_OF_CPU_TIME + "30) seconds of CPU time"));
    }

    @Test
    public void shouldLoadASpecWithinTheLimitExactlyAsWithoutALimit() throws Exception {
        List<String> specs = List.of(
            oneOfOfMissingDocuments(50),
            nestedOneOfsOfMissingDocuments(3, 5),
            chainedSchemas("3.1.0", 6),
            chainedSchemas("3.0.3", 6),
            FileReader.readFileFromClassPathOrPath("org/mockserver/openapi/openapi_petstore_example.json"),
            FileReader.readFileFromClassPathOrPath("org/mockserver/openapi/openapi_31_features.yaml")
        );
        for (String shared : specs) {
            // given: a payload no other test loads, so it is parsed here rather than found in the cache; and a clock
            // that never moves, so the limit is checked but never reached
            String spec = shared + "\n \n";
            TestClock withLimit = useClock(read -> 0);
            String limited = written(load(spec, configuration().maxOpenAPILoadCpuSeconds(1L)));
            TestClock withoutLimit = useClock(read -> 0);
            String unlimited = written(load(spec, configuration().maxOpenAPILoadCpuSeconds(0L)));

            // then: more reads than the one at the start show the limit was checked during the load
            assertThat(limited, is(unlimited));
            assertThat(withLimit.cpuReads, greaterThan(1));
            assertThat(withoutLimit.cpuReads, is(0));
        }
    }

    @Test
    public void shouldNotLimitALoadWhenItsCpuTimeCannotBeMeasured() throws Exception {
        // given
        String spec = oneOfOfMissingDocuments(50);
        useClock(read -> -1);

        // when
        String unmeasured = written(load(spec, configuration().maxOpenAPILoadCpuSeconds(1L)));

        // then
        useClock(read -> 0);
        assertThat(unmeasured, is(written(load(spec, configuration().maxOpenAPILoadCpuSeconds(0L)))));
    }

    @Test
    public void shouldStopLimitingALoadWhoseCpuTimeCanNoLongerBeMeasured() throws Exception {
        // given: the clock fails at its fourth read, and reads far past the limit after that
        String spec = oneOfOfMissingDocuments(50);
        TestClock failing = useClock(read -> read < 3 ? 0 : read == 3 ? -1 : SECONDS.toNanos(1000));

        // when
        String unmeasured = written(load(spec, configuration().maxOpenAPILoadCpuSeconds(1L)));

        // then: the load stopped reading the clock once it failed, and loaded as without a limit
        assertThat(failing.cpuReads, is(4));
        useClock(read -> 0);
        assertThat(unmeasured, is(written(load(spec, configuration().maxOpenAPILoadCpuSeconds(0L)))));
    }

    @Test
    public void shouldServeACachedSpecWithoutReadingTheLimitAgain() {
        // given: the spec loaded with no limit
        String spec = oneOfOfMissingDocuments(50);
        useClock(read -> 0);
        try {
            OpenAPIParser.LoadedSpec loaded = OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration().maxOpenAPILoadCpuSeconds(0L));
            TestClock pastAnyLimit = useClock(read -> SECONDS.toNanos(1000));

            // when: it is read again under a limit a parse would now be refused by
            OpenAPIParser.LoadedSpec cached = OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration().maxOpenAPILoadCpuSeconds(1L));

            // then: the cached parse is served, and its CPU time is not measured, as the limit is not part of the key
            assertThat(cached, sameInstance(loaded));
            assertThat(pastAnyLimit.cpuReads, is(0));
        } finally {
            OpenAPIParser.clearCache(spec);
        }
    }

    @Test
    public void shouldRefuseAnOpenAPI30SpecWhoseResolutionUsesMoreCpuTimeThanTheLimit() {
        // given: CPU time passes the limit only while swagger-parser fully resolves the spec
        String spec = chainedSchemas("3.0.3", 10);
        useClock(read -> 0);
        assertThat(load(spec, configuration().maxOpenAPILoadCpuSeconds(30L)).openAPI().getPaths().size(), is(1));
        useClockPassingInside(RESOLVER_CLASS, 60);

        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec, configuration().maxOpenAPILoadCpuSeconds(30L)));

        // then
        assertThat(exception.getMessage(), startsWith(OUT_OF_CPU_TIME + "30) seconds of CPU time"));
    }

    @Test
    public void shouldRefuseASwagger2SpecWhoseResolutionUsesMoreCpuTimeThanTheLimit() throws Exception {
        // given
        Path spec = temporaryFolder.newFile("swagger.json").toPath();
        Files.writeString(spec, swagger2ChainedSchemas(40), StandardCharsets.UTF_8);
        useClock(read -> 0);
        assertThat(load(spec.toString(), configuration().maxOpenAPILoadCpuSeconds(30L)).openAPI().getPaths().size(), is(1));
        useClockPassingInside(RESOLVER_CLASS, 60);

        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec.toString(), configuration().maxOpenAPILoadCpuSeconds(30L)));

        // then
        assertThat(exception.getMessage(), startsWith(OUT_OF_CPU_TIME + "30) seconds of CPU time"));
    }

    @Test
    public void shouldCacheNothingAndHoldNoLoadOfASpecRefusedForCpuTime() throws Exception {
        // given
        String spec = oneOfOfMissingDocuments(50);
        useClock(read -> SECONDS.toNanos(60 * read));
        assertThrows(IllegalArgumentException.class, () -> OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration().maxOpenAPILoadCpuSeconds(120L)));
        ExecutorService otherThread = Executors.newSingleThreadExecutor();
        try {
            assertThat(OpenAPIParser.isCached(spec), is(false));

            // when: another thread, on its own clock, loads the same spec with no limit
            OpenAPIParser.LoadedSpec loaded = otherThread.submit(() -> OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration().maxOpenAPILoadCpuSeconds(0L))).get(60, SECONDS);

            // then: it loads, rather than waiting on, or finding, the refused load
            assertThat(loaded.openAPI().getPaths().size(), is(1));
        } finally {
            otherThread.shutdownNow();
            OpenAPIParser.clearCache(spec);
        }
    }

    @Test
    public void shouldRefuseALaterLoadUnderTheSameLimitWithoutLoadingTheSpecAgain() throws Exception {
        // given
        String spec = oneOfOfMissingDocuments(50) + "\n\n";
        useClock(read -> SECONDS.toNanos(60 * read));
        assertThrows(IllegalArgumentException.class, () -> OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration().maxOpenAPILoadCpuSeconds(120L)));
        try {
            TestClock later = useClock(read -> SECONDS.toNanos(60 * read));

            // when
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration().maxOpenAPILoadCpuSeconds(120L)));

            // then: refused as before, without reading the clock, so without loading
            assertThat(refused.getMessage(), is(OUT_OF_CPU_TIME + "120) seconds of CPU time; raise maxOpenAPILoadCpuSeconds, or set it to 0 for no limit, to load it"));
            assertThat(later.cpuReads, is(0));

            // and: clearing the spec from the cache loads it again, and so does turning the limit off
            OpenAPIParser.clearCache(spec);
            TestClock cleared = useClock(read -> SECONDS.toNanos(60 * read));
            assertThrows(IllegalArgumentException.class, () -> OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration().maxOpenAPILoadCpuSeconds(120L)));
            assertThat(cleared.cpuReads, greaterThan(0));
            OpenAPILoadCpuLimit.TEST_CLOCK.remove();
            assertThat(OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration().maxOpenAPILoadCpuSeconds(0L)).openAPI().getPaths().size(), is(1));
        } finally {
            OpenAPIParser.clearCache(spec);
        }
    }

    @Test(timeout = 60_000)
    public void shouldRefuseALoadWaitingOnALoadRefusedUnderTheSameLimitWithoutLoadingItAgain() throws Exception {
        // given: one thread loading a spec, held in its first check of the clock, and a second waiting on that load
        String spec = oneOfOfMissingDocuments(50) + "\n\n\n";
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<TestClock> waiterClock = new AtomicReference<>();
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<Throwable> first = threads.submit(() -> {
                useClock(read -> {
                    if (read == 1) {
                        loading.countDown();
                        awaitUninterruptibly(release);
                    }
                    return SECONDS.toNanos(1_000 * read);
                });
                return failureOf(() -> OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration().maxOpenAPILoadCpuSeconds(120L)));
            });
            assertThat(loading.await(30, SECONDS), is(true));
            AtomicReference<Thread> waiterThread = new AtomicReference<>();
            Future<Throwable> waiter = threads.submit(() -> {
                waiterThread.set(Thread.currentThread());
                waiterClock.set(useClock(read -> SECONDS.toNanos(1_000 * read)));
                return failureOf(() -> OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration().maxOpenAPILoadCpuSeconds(120L)));
            });
            while (!waitingOnAnotherLoad(waiterThread.get())) {
                Thread.onSpinWait();
            }

            // when
            release.countDown();

            // then: both are refused, and the waiter never read its clock, so never loaded the spec
            String refusedUnder120 = OUT_OF_CPU_TIME + "120) seconds of CPU time; raise maxOpenAPILoadCpuSeconds, or set it to 0 for no limit, to load it";
            assertThat(first.get(30, SECONDS).getMessage(), is(refusedUnder120));
            assertThat(waiter.get(30, SECONDS).getMessage(), is(refusedUnder120));
            assertThat(waiterClock.get().cpuReads, is(0));
        } finally {
            release.countDown();
            threads.shutdownNow();
            OpenAPIParser.clearCache(spec);
        }
    }

    @Test(timeout = 60_000)
    public void shouldLoadASpecAgainWhenItWasClearedWhileARefusedLoadOfItWasUnderWay() throws Exception {
        // given: a load held in its first check of the clock, and the spec cleared from the cache meanwhile
        String spec = oneOfOfMissingDocuments(50) + "\n\n\n\n";
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try {
            Future<Throwable> first = thread.submit(() -> {
                useClock(read -> {
                    if (read == 1) {
                        loading.countDown();
                        awaitUninterruptibly(release);
                    }
                    return SECONDS.toNanos(1_000 * read);
                });
                return failureOf(() -> OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration().maxOpenAPILoadCpuSeconds(120L)));
            });
            assertThat(loading.await(30, SECONDS), is(true));
            OpenAPIParser.clearCache(spec);
            release.countDown();
            assertThat(first.get(30, SECONDS).getMessage(), startsWith(OUT_OF_CPU_TIME + "120)"));
            TestClock later = useClock(read -> SECONDS.toNanos(1_000 * read));

            // when
            assertThrows(IllegalArgumentException.class, () -> OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration().maxOpenAPILoadCpuSeconds(120L)));

            // then: the spec was loaded again, as the refusal of the load under way was not recorded
            assertThat(later.cpuReads, greaterThan(0));
        } finally {
            release.countDown();
            thread.shutdownNow();
            OpenAPIParser.clearCache(spec);
        }
    }

    private static boolean waitingOnAnotherLoad(Thread thread) {
        return thread != null && thread.getState() == Thread.State.WAITING
            && Arrays.stream(thread.getStackTrace()).anyMatch(frame -> frame.getClassName().equals(CompletableFuture.class.getName()) && frame.getMethodName().equals("join"));
    }

    private static Throwable failureOf(Runnable load) {
        try {
            load.run();
            return null;
        } catch (RuntimeException failure) {
            return failure;
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // the timeout fails the test, rather than the build, if the limit stops working: in full the load takes minutes
    @Test(timeout = 60_000)
    public void shouldRefuseAReallySlowSpecOnceItHasUsedTheLimitOfRealCpuTime() {
        // given: the thread's own clock, and a spec that takes minutes of CPU to load in full
        String spec = nestedOneOfsOfMissingDocuments(50, 80);

        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec, configuration().maxOpenAPILoadCpuSeconds(1L)));

        // then
        assertThat(exception.getMessage(), startsWith(OUT_OF_CPU_TIME + "1) seconds of CPU time"));
    }
}
