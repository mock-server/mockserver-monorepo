package org.mockserver.socket.tls;

import org.junit.After;
import org.junit.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;

public class HostServerSslContextsTest {

    private final ExecutorService executor = Executors.newFixedThreadPool(2);

    @After
    public void stopExecutor() {
        executor.shutdownNow();
    }

    @Test
    public void shouldBuildAgainForACallerThatJoinedABuildForOtherInputs() throws Exception {
        HostServerSslContexts contexts = new HostServerSslContexts();
        Object oldInputs = new Object();
        Object newInputs = new Object();
        CountDownLatch building = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger builds = new AtomicInteger();
        AtomicInteger checksOfTheJoinedEntry = new AtomicInteger();

        CompletableFuture<HostServerSslContexts.Entry> oldCaller = CompletableFuture.supplyAsync(() -> contexts.getOrBuild(
            "joined.host.test",
            entry -> entry.inputs == oldInputs,
            host -> {
                builds.incrementAndGet();
                building.countDown();
                await(release);
                return new HostServerSslContexts.Entry(null, null, oldInputs);
            },
            10,
            dropped -> {
            }
        ), executor);
        assertThat(building.await(30, TimeUnit.SECONDS), is(true));
        AtomicReference<HostServerSslContexts.Entry> newResult = new AtomicReference<>();
        Thread newCaller = new Thread(() -> newResult.set(contexts.getOrBuild(
            "joined.host.test",
            entry -> {
                if (entry.inputs == oldInputs) {
                    checksOfTheJoinedEntry.incrementAndGet();
                }
                return entry.inputs == newInputs;
            },
            host -> {
                builds.incrementAndGet();
                return new HostServerSslContexts.Entry(null, null, newInputs);
            },
            10,
            dropped -> {
            }
        )));
        newCaller.start();
        // parked in the join of the running build, the only place getOrBuild waits
        awaitWaiting(newCaller);
        assertThat("not checked before the build it joined finished", checksOfTheJoinedEntry.get(), is(0));
        release.countDown();
        newCaller.join(TimeUnit.SECONDS.toMillis(30));

        assertThat(oldCaller.get(30, TimeUnit.SECONDS).inputs, is(sameInstance(oldInputs)));
        assertThat("the joined result was for other inputs, so it was not handed back", newResult.get().inputs, is(sameInstance(newInputs)));
        // once as the joined result, once as the entry that build stored, then this caller builds its own: never in a loop
        assertThat(checksOfTheJoinedEntry.get(), is(2));
        assertThat(builds.get(), is(2));
        assertThat(contexts.get("joined.host.test").inputs, is(sameInstance(newInputs)));
    }

    private static void awaitWaiting(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (thread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat("waiting for the running build", thread.getState(), is(Thread.State.WAITING));
    }

    @Test
    public void shouldShareARunningBuildWithACallerItIsValidFor() throws Exception {
        HostServerSslContexts contexts = new HostServerSslContexts();
        Object inputs = new Object();
        CountDownLatch building = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger builds = new AtomicInteger();

        CompletableFuture<HostServerSslContexts.Entry> first = CompletableFuture.supplyAsync(() -> contexts.getOrBuild(
            "shared.host.test",
            entry -> entry.inputs == inputs,
            host -> {
                builds.incrementAndGet();
                building.countDown();
                await(release);
                return new HostServerSslContexts.Entry(null, null, inputs);
            },
            10,
            dropped -> {
            }
        ), executor);
        assertThat(building.await(30, TimeUnit.SECONDS), is(true));
        AtomicReference<HostServerSslContexts.Entry> second = new AtomicReference<>();
        Thread secondCaller = new Thread(() -> second.set(contexts.getOrBuild(
            "shared.host.test",
            entry -> entry.inputs == inputs,
            host -> {
                builds.incrementAndGet();
                return new HostServerSslContexts.Entry(null, null, inputs);
            },
            10,
            dropped -> {
            }
        )));
        secondCaller.start();
        awaitWaiting(secondCaller);
        release.countDown();
        secondCaller.join(TimeUnit.SECONDS.toMillis(30));

        assertThat(second.get(), is(sameInstance(first.get(30, TimeUnit.SECONDS))));
        assertThat(builds.get(), is(1));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
        }
    }
}
