package org.mockserver.openapi;

import org.junit.Test;
import org.mockserver.cache.RetainedSize;

import java.io.UncheckedIOException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.junit.Assert.assertThrows;

/**
 * A load refused for CPU time is remembered for a while and refused again, without loading, for the same spec, key and
 * limit only. A clock the test moves stands in for the wall clock, and a loader that counts its runs stands in for a
 * spec load.
 */
public class OpenAPILoadRefusalsTest {

    private static final String SPEC = "{\"openapi\":\"3.1.0\"}";
    private static final String REST_OF_KEY = "rest";
    private static final String REFUSED_UNDER_120 = "Unable to load API spec, loading it used more than maxOpenAPILoadCpuSeconds (120) seconds of CPU time; raise maxOpenAPILoadCpuSeconds, or set it to 0 for no limit, to load it";

    private final AtomicLong now = new AtomicLong(1_000);
    private final AtomicInteger loads = new AtomicInteger();
    // run once, inside the next read of the clock, so a test can act while a refusal is being looked up
    private final AtomicReference<Runnable> onNextClockRead = new AtomicReference<>();
    private final OpenAPILoadRefusals refusals = new OpenAPILoadRefusals(3, 60_000, () -> {
        Runnable action = onNextClockRead.getAndSet(null);
        if (action != null) {
            action.run();
        }
        return now.get();
    });

    /** a loader that counts its runs and fails as {@code failure} gives, or returns "loaded" when it gives null */
    private Supplier<String> loader(Supplier<RuntimeException> failure) {
        return () -> {
            loads.incrementAndGet();
            RuntimeException thrown = failure.get();
            if (thrown != null) {
                throw thrown;
            }
            return "loaded";
        };
    }

    private Supplier<String> refusedFor(long seconds) {
        return loader(() -> OpenAPILoadRefusals.loadError(new OpenAPILoadCpuLimit.OutOfCpuTime(seconds)));
    }

    private Supplier<String> loading() {
        return loader(() -> null);
    }

    private void refuse(String spec, Object restOfKey, long seconds) {
        assertThrows(IllegalArgumentException.class, () -> refusals.load(spec, restOfKey, seconds, refusedFor(seconds)));
    }

    @Test
    public void shouldRefuseALaterLoadUnderTheSameLimitWithoutLoading() {
        // given
        IllegalArgumentException first = assertThrows(IllegalArgumentException.class, () -> refusals.load(SPEC, REST_OF_KEY, 120, refusedFor(120)));

        // when
        IllegalArgumentException second = assertThrows(IllegalArgumentException.class, () -> refusals.load(SPEC, REST_OF_KEY, 120, loading()));

        // then
        assertThat(loads.get(), is(1));
        assertThat(first.getMessage(), is(REFUSED_UNDER_120));
        assertThat(second.getMessage(), is(REFUSED_UNDER_120));
    }

    @Test
    public void shouldLoadUnderARaisedLoweredOrNoLimit() {
        // given
        refuse(SPEC, REST_OF_KEY, 120);

        // when / then
        assertThat(refusals.load(SPEC, REST_OF_KEY, 121, loading()), is("loaded"));
        assertThat(refusals.load(SPEC, REST_OF_KEY, 0, loading()), is("loaded"));
        assertThat(refusals.load(SPEC, REST_OF_KEY, 60, loading()), is("loaded"));
        assertThat(loads.get(), is(4));
    }

    @Test
    public void shouldLoadAChangedSpecOrTheSameSpecUnderAnotherKey() {
        // given
        refuse(SPEC, REST_OF_KEY, 120);

        // when / then
        assertThat(refusals.load(SPEC + " ", REST_OF_KEY, 120, loading()), is("loaded"));
        assertThat(refusals.load(SPEC, "other rest", 120, loading()), is("loaded"));
        assertThat(loads.get(), is(3));
    }

    @Test
    public void shouldLoadASpecWhoseHashIsTheSameAsARefusedOne() {
        // given: "Aa" and "BB" have the same String hash
        refuse("Aa", REST_OF_KEY, 120);

        // when
        String loaded = refusals.load("BB", REST_OF_KEY, 120, loading());

        // then
        assertThat(loaded, is("loaded"));
        assertThat(loads.get(), is(2));
    }

    @Test
    public void shouldLoadUnderAnotherKeyWhoseHashIsTheSameAsARefusedOne() {
        // given: "Aa" and "BB" have the same String hash
        refuse(SPEC, "Aa", 120);

        // when
        String loaded = refusals.load(SPEC, "BB", 120, loading());

        // then
        assertThat(loaded, is("loaded"));
        assertThat(loads.get(), is(2));
    }

    @Test
    public void shouldRememberNoFailureButARefusalForCpuTime() {
        // given: a parse error, a size refusal, a failure to read the spec and a refusal for CPU time thrown another way
        refusals.load(SPEC, REST_OF_KEY, 120, loader(() -> null));
        assertThrows(IllegalArgumentException.class, () -> refusals.load(SPEC, REST_OF_KEY, 120, loader(() -> new IllegalArgumentException("Unable to load API spec, bad yaml"))));
        assertThrows(IllegalArgumentException.class, () -> refusals.load(SPEC, REST_OF_KEY, 120, loader(() -> OpenAPILoadRefusals.loadError(new OpenAPISpecTooLargeException("too large")))));
        assertThrows(UncheckedIOException.class, () -> refusals.load(SPEC, REST_OF_KEY, 120, loader(() -> new UncheckedIOException(new java.io.IOException("connection refused")))));
        assertThrows(IllegalStateException.class, () -> refusals.load(SPEC, REST_OF_KEY, 120, loader(() -> new IllegalStateException(new OpenAPILoadCpuLimit.OutOfCpuTime(120)))));

        // when
        String loaded = refusals.load(SPEC, REST_OF_KEY, 120, loading());

        // then
        assertThat(loaded, is("loaded"));
        assertThat(loads.get(), is(6));
        assertThat(refusals.size(), is(0));
    }

    @Test
    public void shouldLoadAgainOnceTheRefusalIsOlderThanItsTimeHoweverOftenItWasRefusedAgain() {
        // given
        refuse(SPEC, REST_OF_KEY, 120);
        now.addAndGet(59_999);
        assertThrows(IllegalArgumentException.class, () -> refusals.load(SPEC, REST_OF_KEY, 120, loading()));
        assertThat(loads.get(), is(1));

        // when
        now.addAndGet(1);
        String loaded = refusals.load(SPEC, REST_OF_KEY, 120, loading());

        // then
        assertThat(loaded, is("loaded"));
        assertThat(loads.get(), is(2));
        assertThat(refusals.size(), is(0));
    }

    @Test
    public void shouldKeepAtMostItsNumberOfRefusalsForgettingTheOldest() {
        // given
        for (int spec = 0; spec < 4; spec++) {
            refuse(SPEC + spec, REST_OF_KEY, 120);
        }

        // when / then
        assertThat(refusals.size(), is(3));
        assertThrows(IllegalArgumentException.class, () -> refusals.load(SPEC + 3, REST_OF_KEY, 120, loading()));
        assertThat(loads.get(), is(4));
        assertThat(refusals.load(SPEC + 0, REST_OF_KEY, 120, loading()), is("loaded"));
        assertThat(loads.get(), is(5));
    }

    @Test
    public void shouldForgetEveryRefusalOfASpec() {
        // given
        refuse(SPEC, REST_OF_KEY, 120);
        refuse(SPEC, "other rest", 120);
        refuse("other spec", REST_OF_KEY, 120);

        // when
        refusals.forget(SPEC);

        // then
        assertThat(refusals.size(), is(1));
        assertThat(refusals.load(SPEC, REST_OF_KEY, 120, loading()), is("loaded"));
        assertThat(refusals.load(SPEC, "other rest", 120, loading()), is("loaded"));
        assertThrows(IllegalArgumentException.class, () -> refusals.load("other spec", REST_OF_KEY, 120, loading()));
    }

    @Test
    public void shouldNotRecordTheRefusalOfALoadUnderWayWhenItsSpecIsForgotten() {
        // given: the spec is forgotten, as a re-import does, while a load of it is under way and then refused
        assertThrows(IllegalArgumentException.class, () -> refusals.load(SPEC, REST_OF_KEY, 120, loader(() -> {
            refusals.forget(SPEC);
            return OpenAPILoadRefusals.loadError(new OpenAPILoadCpuLimit.OutOfCpuTime(120));
        })));

        // when
        String loaded = refusals.load(SPEC, REST_OF_KEY, 120, loading());

        // then
        assertThat(loaded, is("loaded"));
        assertThat(loads.get(), is(2));
    }

    @Test
    public void shouldNotHandOutARefusalForgottenWhileItWasLookedUp() {
        // given: a refusal, and its spec forgotten inside the lookup, after the refusal was found
        refuse(SPEC, REST_OF_KEY, 120);
        onNextClockRead.set(() -> refusals.forget(SPEC));

        // when
        String loaded = refusals.load(SPEC, REST_OF_KEY, 120, loading());

        // then
        assertThat(loaded, is("loaded"));
        assertThat(loads.get(), is(2));
    }

    @Test
    public void shouldHoldNoTextOfARefusedSpec() {
        // given
        String largeSpec = "x".repeat(1_000_000);

        // when
        refuse(largeSpec, REST_OF_KEY, 120);

        // then
        assertThat(refusals.size(), is(1));
        assertThat(RetainedSize.estimate(10_000_000, refusals), lessThan(4_096L));
        assertThrows(IllegalArgumentException.class, () -> refusals.load("x".repeat(1_000_000), REST_OF_KEY, 120, loading()));
        assertThat(loads.get(), is(1));
    }
}
