package org.mockserver.socket.tls;

import io.netty.handler.ssl.SslContext;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;
import static org.mockserver.testing.AllocationMeasurement.assumeC1Only;

/**
 * Every TLS handshake that names a host looks its server context up, so a handshake for a cached host must cost no
 * more than the shared-certificate lookup it replaced, and allocate next to nothing.
 */
public class PerHostServerCertificateLookupCostTest {

    // a cached per-host lookup allocates nothing; below the smallest object, so one object per lookup fails
    private static final long MAX_BYTES_PER_LOOKUP = 8;
    private static final int LOOKUPS = 200_000;
    // the least of several measurements: background work can only add bytes, never remove the code's own
    private static final int ATTEMPTS = 3;
    // where the lookups put their result, so the JIT cannot discard them
    private static volatile SslContext served;
    private static volatile Object allocated;

    @Test
    public void shouldAllocateNextToNothingToServeACachedHost() {
        String host = "allocation.per-host.test";
        // the lookup SniHandler ran before per-host certificates, for a host already on the shared certificate
        Configuration sharedConfiguration = configuration();
        NettySslContextFactory sharedFactory = new NettySslContextFactory(sharedConfiguration, new MockServerLogger(), true);
        sharedConfiguration.addSubjectAlternativeName(host);
        sharedFactory.createServerSslContext();
        Runnable sharedLookup = () -> {
            sharedConfiguration.addSubjectAlternativeName(host);
            served = sharedFactory.cachedServerSslContext();
        };
        NettySslContextFactory factory = new NettySslContextFactory(configuration(), new MockServerLogger(), true);
        factory.createServerSslContext(host);
        Runnable perHostLookup = () -> served = factory.cachedServerSslContext(host);

        long sharedBytes = bytesPerLookup(sharedLookup);
        assertThat(served, is(notNullValue()));
        long perHostBytes = bytesPerLookup(perHostLookup);
        assertThat(served, is(notNullValue()));

        assertThat("bytes allocated per cached per-host lookup", perHostBytes, lessThan(MAX_BYTES_PER_LOOKUP));
        assertThat("bytes allocated per cached per-host lookup (shared lookup: " + sharedBytes + ")", perHostBytes, lessThanOrEqualTo(sharedBytes));
    }

    @Test
    public void shouldSeeAnAllocationOfOneObjectPerLookup() {
        assumeC1Only("the measurement's sensitivity");
        String host = "sensitivity.per-host.test";
        NettySslContextFactory factory = new NettySslContextFactory(configuration(), new MockServerLogger(), true);
        factory.createServerSslContext(host);
        Runnable allocatingLookup = () -> {
            served = factory.cachedServerSslContext(host);
            allocated = new Object();
        };

        long bytes = bytesPerLookup(allocatingLookup);

        assertThat("one object per lookup must fail the bound", bytes, greaterThanOrEqualTo(MAX_BYTES_PER_LOOKUP));
        assertThat(served, is(notNullValue()));
    }

    private static long bytesPerLookup(Runnable lookup) {
        run(lookup);
        long least = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            long before = allocatedBytes();
            run(lookup);
            least = Math.min(least, (allocatedBytes() - before) / LOOKUPS);
        }
        return least;
    }

    private static void run(Runnable lookup) {
        for (int i = 0; i < LOOKUPS; i++) {
            lookup.run();
        }
    }
}
