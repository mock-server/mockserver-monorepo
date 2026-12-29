package org.mockserver.socket.tls;

import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.handler.ssl.SslContext;
import io.netty.util.ReferenceCountUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;

import javax.net.ssl.SSLEngine;
import java.math.BigInteger;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.socket.tls.InMemoryTlsHandshake.servedLeafCertificate;

/**
 * A host a TLS client names is served a certificate for that host alone, held in a bounded cache, while clients
 * that name no host, an IP address or a host the shared certificate already names get the shared certificate.
 */
public class PerHostServerCertificatesTest {

    private static final int GENERAL_NAME_DNS = 2;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void shouldServeEachHostACertificateNamingOnlyThatHost() throws Exception {
        Configuration configuration = configuration();
        NettySslContextFactory factory = new NettySslContextFactory(configuration, new MockServerLogger(), true);
        SslContext shared = factory.createServerSslContext();
        X509Certificate sharedLeaf = servedLeafCertificate(shared, null, factory.trustCertificateChain(null)[0]);

        SslContext first = factory.createServerSslContext("first.per-host.test");
        SslContext second = factory.createServerSslContext("second.per-host.test");
        X509Certificate firstLeaf = servedLeafCertificate(first, "first.per-host.test", factory.trustCertificateChain(null)[0]);
        X509Certificate secondLeaf = servedLeafCertificate(second, "second.per-host.test", factory.trustCertificateChain(null)[0]);

        assertThat(dnsNames(firstLeaf), contains("first.per-host.test"));
        assertThat(dnsNames(secondLeaf), contains("second.per-host.test"));
        assertThat(firstLeaf.getSubjectX500Principal().getName(), containsString("CN=first.per-host.test"));
        assertThat("issued for the shared leaf's key pair", firstLeaf.getPublicKey(), is(sharedLeaf.getPublicKey()));
        assertThat("issued for the shared leaf's key pair", secondLeaf.getPublicKey(), is(sharedLeaf.getPublicKey()));
        firstLeaf.verify(factory.trustCertificateChain(null)[0].getPublicKey());
        // the shared certificate and its context are untouched by either host
        assertThat(factory.createServerSslContext(), is(sameInstance(shared)));
        assertThat(configuration.sslSubjectAlternativeNameDomains(), not(hasItem("first.per-host.test")));
        assertThat(configuration.sslSubjectAlternativeNameDomains(), not(hasItem("second.per-host.test")));
    }

    @Test
    public void shouldServeTheSharedContextWhenNoHostIsNamed() {
        NettySslContextFactory factory = new NettySslContextFactory(configuration(), new MockServerLogger(), true);
        SslContext shared = factory.createServerSslContext();

        assertThat(factory.createServerSslContext(null), is(sameInstance(shared)));
        assertThat(factory.createServerSslContext(""), is(sameInstance(shared)));
        assertThat(factory.cachedServerSslContext(null), is(sameInstance(shared)));
        assertThat(factory.hostServerSslContextCount(), is(0));
    }

    @Test
    public void shouldServeTheSharedCertificateForAnIpAddressAndAddTheAddressToIt() throws Exception {
        Configuration configuration = configuration();
        NettySslContextFactory factory = new NettySslContextFactory(configuration, new MockServerLogger(), true);

        SslContext served = factory.createServerSslContext("10.20.30.40");

        assertThat(served, is(sameInstance(factory.createServerSslContext())));
        assertThat(configuration.sslSubjectAlternativeNameIps(), hasItem("10.20.30.40"));
        assertThat(factory.hostServerSslContextCount(), is(0));
    }

    @Test
    public void shouldServeTheSharedCertificateForAHostItAlreadyNames() throws Exception {
        Configuration configuration = configuration().sslSubjectAlternativeNameDomains("localhost", "configured.per-host.test");
        NettySslContextFactory factory = new NettySslContextFactory(configuration, new MockServerLogger(), true);
        SslContext shared = factory.createServerSslContext();

        assertThat(factory.cachedServerSslContext("localhost"), is(sameInstance(shared)));
        assertThat(factory.createServerSslContext("configured.per-host.test"), is(sameInstance(shared)));
        assertThat(dnsNames(servedLeafCertificate(shared, "configured.per-host.test", factory.trustCertificateChain(null)[0])), hasItem("configured.per-host.test"));
        assertThat(factory.hostServerSslContextCount(), is(0));
    }

    @Test
    public void shouldServeACachedHostWithoutBuildingItsContextAgain() {
        NettySslContextFactory factory = new NettySslContextFactory(configuration(), new MockServerLogger(), true);
        SslContext shared = factory.createServerSslContext();
        assertThat("not yet built, so the caller must build it off the event loop", factory.cachedServerSslContext("cached.per-host.test"), is(nullValue()));

        SslContext built = factory.createServerSslContext("cached.per-host.test");

        for (int i = 0; i < 10; i++) {
            assertThat(factory.cachedServerSslContext("cached.per-host.test"), is(sameInstance(built)));
            assertThat(factory.createServerSslContext("cached.per-host.test"), is(sameInstance(built)));
        }
        assertThat(factory.cachedServerSslContext(), is(sameInstance(shared)));
        assertThat(factory.hostServerSslContextCount(), is(1));
    }

    @Test
    public void shouldDropTheLeastRecentlyUsedHostPastTheLimitAndIssueItAgainOnReturn() throws Exception {
        NettySslContextFactory factory = new NettySslContextFactory(configuration().maxPerHostCertificates(3), new MockServerLogger(), true);
        SslContext one = factory.createServerSslContext("one.per-host.test");
        SslContext two = factory.createServerSslContext("two.per-host.test");
        SslContext three = factory.createServerSslContext("three.per-host.test");
        BigInteger twoSerial = servedLeafCertificate(two, "two.per-host.test", factory.trustCertificateChain(null)[0]).getSerialNumber();
        // used again, so "two" is now the least recently used
        assertThat(factory.cachedServerSslContext("one.per-host.test"), is(sameInstance(one)));

        SslContext four = factory.createServerSslContext("four.per-host.test");

        assertThat(factory.hostServerSslContextCount(), is(3));
        assertThat(factory.cachedServerSslContext("one.per-host.test"), is(sameInstance(one)));
        assertThat(factory.cachedServerSslContext("three.per-host.test"), is(sameInstance(three)));
        assertThat(factory.cachedServerSslContext("four.per-host.test"), is(sameInstance(four)));
        assertThat("dropped", factory.cachedServerSslContext("two.per-host.test"), is(nullValue()));

        SslContext twoAgain = factory.createServerSslContext("two.per-host.test");
        X509Certificate twoAgainLeaf = servedLeafCertificate(twoAgain, "two.per-host.test", factory.trustCertificateChain(null)[0]);
        assertThat(dnsNames(twoAgainLeaf), contains("two.per-host.test"));
        assertThat("issued again", twoAgainLeaf.getSerialNumber(), is(not(twoSerial)));
        assertThat(factory.hostServerSslContextCount(), is(3));
    }

    @Test
    public void shouldCountABlockingRequestForACachedHostAsAUse() {
        NettySslContextFactory factory = new NettySslContextFactory(configuration().maxPerHostCertificates(3), new MockServerLogger(), true);
        SslContext one = factory.createServerSslContext("one.recency.test");
        factory.createServerSslContext("two.recency.test");
        SslContext three = factory.createServerSslContext("three.recency.test");
        // used again through the blocking path, so "two" is now the least recently used
        assertThat(factory.createServerSslContext("one.recency.test"), is(sameInstance(one)));

        SslContext four = factory.createServerSslContext("four.recency.test");

        assertThat(factory.cachedServerSslContext("one.recency.test"), is(sameInstance(one)));
        assertThat(factory.cachedServerSslContext("three.recency.test"), is(sameInstance(three)));
        assertThat(factory.cachedServerSslContext("four.recency.test"), is(sameInstance(four)));
        assertThat("dropped", factory.cachedServerSslContext("two.recency.test"), is(nullValue()));
    }

    @Test
    public void shouldServeTheCachedContextForAHostNamedWithATrailingDot() throws Exception {
        NettySslContextFactory factory = new NettySslContextFactory(configuration(), new MockServerLogger(), true);
        SslContext built = factory.createServerSslContext("trailing.per-host.test");

        assertThat(factory.cachedServerSslContext("trailing.per-host.test."), is(sameInstance(built)));
        assertThat(factory.createServerSslContext("trailing.per-host.test."), is(sameInstance(built)));
        assertThat(dnsNames(servedLeafCertificate(built, "trailing.per-host.test", factory.trustCertificateChain(null)[0])), contains("trailing.per-host.test"));
        assertThat(factory.hostServerSslContextCount(), is(1));
    }

    @Test
    public void shouldServeTheSharedCertificateForAnIpv6Address() {
        for (String address : Arrays.asList("2001:db8::1", "fe80::1", "[2001:db8::1]:443", "::1")) {
            Configuration configuration = configuration();
            NettySslContextFactory factory = new NettySslContextFactory(configuration, new MockServerLogger(), true);

            assertThat(address, configuration.perHostCertificateName(address), is(nullValue()));
            assertThat(address, factory.createServerSslContext(address), is(sameInstance(factory.createServerSslContext())));
            assertThat(address, factory.hostServerSslContextCount(), is(0));
        }
    }

    @Test
    public void shouldServeTheSharedCertificateOnceItNamesAHostThatHadItsOwn() {
        Configuration configuration = configuration();
        NettySslContextFactory factory = new NettySslContextFactory(configuration, new MockServerLogger(), true);
        SslContext perHost = factory.createServerSslContext("joins.per-host.test");
        assertThat(factory.cachedServerSslContext("joins.per-host.test"), is(sameInstance(perHost)));

        // as an expectation's Host header does
        configuration.addSubjectAlternativeName("joins.per-host.test");
        SslContext shared = factory.createServerSslContext();

        assertThat(factory.cachedServerSslContext("joins.per-host.test"), is(sameInstance(shared)));
        assertThat(factory.createServerSslContext("joins.per-host.test"), is(sameInstance(shared)));
    }

    @Test
    public void shouldServeTheSharedCertificateForAWildcardName() {
        Configuration configuration = configuration();
        NettySslContextFactory factory = new NettySslContextFactory(configuration, new MockServerLogger(), true);

        assertThat(configuration.perHostCertificateName("*.wildcard.per-host.test"), is(nullValue()));
        assertThat(factory.createServerSslContext("*.wildcard.per-host.test"), is(sameInstance(factory.createServerSslContext())));
        assertThat(factory.hostServerSslContextCount(), is(0));
    }

    @Test
    public void shouldBuildOnceForConcurrentRequestsForOneNewHost() throws Exception {
        NettySslContextFactory factory = new NettySslContextFactory(configuration(), new MockServerLogger(), true);
        factory.createServerSslContext();
        int requests = 16;
        ExecutorService executor = Executors.newFixedThreadPool(requests);
        try {
            for (int round = 0; round < 5; round++) {
                String host = "round-" + round + ".concurrent.per-host.test";
                CountDownLatch start = new CountDownLatch(1);
                List<Future<SslContext>> served = new ArrayList<>();
                for (int i = 0; i < requests; i++) {
                    served.add(executor.submit(() -> {
                        start.await();
                        return factory.createServerSslContext(host);
                    }));
                }
                start.countDown();
                Set<SslContext> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
                for (Future<SslContext> future : served) {
                    distinct.add(future.get(60, TimeUnit.SECONDS));
                }
                assertThat("contexts built for " + host, distinct.size(), is(1));
                assertThat(factory.hostServerSslContextCount(), is(round + 1));
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void shouldAddEveryHostToTheSharedCertificateWhenPerHostCertificatesAreOff() throws Exception {
        // a user-supplied certificate: a key and certificate MockServer did not generate this run
        Configuration saved = configuration().preventCertificateDynamicUpdate(true).directoryToSaveDynamicSSLCertificate(temporaryFolder.newFolder().getAbsolutePath());
        new NettySslContextFactory(saved, new MockServerLogger(), true).createServerSslContext();
        for (Configuration configuration : Arrays.asList(
            configuration().maxPerHostCertificates(0),
            configuration().preventCertificateDynamicUpdate(true).directoryToSaveDynamicSSLCertificate(temporaryFolder.newFolder().getAbsolutePath()),
            configuration().privateKeyPath(saved.privateKeyPath()).x509CertificatePath(saved.x509CertificatePath()),
            configuration().proactivelyInitialiseTLS(true).directoryToSaveDynamicSSLCertificate(temporaryFolder.newFolder().getAbsolutePath())
        )) {
            NettySslContextFactory factory = new NettySslContextFactory(configuration, new MockServerLogger(), true);
            assertThat(configuration.perHostCertificatesEnabled(), is(false));

            SslContext served = factory.createServerSslContext("off.per-host.test");

            assertThat(served, is(sameInstance(factory.createServerSslContext())));
            assertThat(configuration.sslSubjectAlternativeNameDomains(), hasItem("off.per-host.test"));
            assertThat(factory.hostServerSslContextCount(), is(0));
        }
    }

    @Test
    public void shouldTurnPerHostCertificatesOffAtRuntime() {
        Configuration configuration = configuration();
        NettySslContextFactory factory = new NettySslContextFactory(configuration, new MockServerLogger(), true);
        SslContext perHost = factory.createServerSslContext("runtime.per-host.test");
        assertThat(factory.cachedServerSslContext("runtime.per-host.test"), is(sameInstance(perHost)));

        configuration.maxPerHostCertificates(0);

        SslContext served = factory.createServerSslContext("runtime.per-host.test");
        assertThat(served, is(not(sameInstance(perHost))));
        assertThat(served, is(sameInstance(factory.createServerSslContext())));
        assertThat(factory.hostServerSslContextCount(), is(0));
    }

    @Test
    public void shouldApplyTheSharedContextsClientAuthenticationProtocolsAndAlpn() throws Exception {
        Configuration configuration = configuration()
            .tlsMutualAuthenticationRequired(true)
            .tlsMutualAuthenticationAllowBundledCa(true)
            .http2Enabled(true);
        NettySslContextFactory factory = new NettySslContextFactory(configuration, new MockServerLogger(), true);
        SslContext shared = factory.createServerSslContext();
        SslContext perHost = factory.createServerSslContext("mtls.per-host.test");
        assertThat(perHost, is(not(sameInstance(shared))));

        SSLEngine sharedEngine = shared.newEngine(UnpooledByteBufAllocator.DEFAULT);
        SSLEngine perHostEngine = perHost.newEngine(UnpooledByteBufAllocator.DEFAULT);
        try {
            assertThat(perHostEngine.getNeedClientAuth(), is(true));
            assertThat(perHostEngine.getNeedClientAuth(), is(sharedEngine.getNeedClientAuth()));
            assertThat(new HashSet<>(Arrays.asList(perHostEngine.getEnabledProtocols())), is(new HashSet<>(Arrays.asList(sharedEngine.getEnabledProtocols()))));
            assertThat(perHost.applicationProtocolNegotiator().protocols(), is(shared.applicationProtocolNegotiator().protocols()));
            assertThat(perHost.applicationProtocolNegotiator().protocols(), hasItem("h2"));
        } finally {
            ReferenceCountUtil.release(sharedEngine);
            ReferenceCountUtil.release(perHostEngine);
        }
    }

    @Test
    public void shouldIssueHostCertificatesFromTheDynamicCertificateAuthorityAndAgainWhenItChanges() throws Exception {
        Configuration configuration = configuration();
        NettySslContextFactory factory = new NettySslContextFactory(configuration, new MockServerLogger(), true);
        X509Certificate fromBundledAuthority = servedLeafCertificate(factory.createServerSslContext("ca.per-host.test"), "ca.per-host.test", factory.trustCertificateChain(null)[0]);

        configuration
            .dynamicallyCreateCertificateAuthorityCertificate(true)
            .directoryToSaveDynamicSSLCertificate(temporaryFolder.newFolder().getAbsolutePath());
        X509Certificate fromDynamicAuthority = servedLeafCertificate(factory.createServerSslContext("ca.per-host.test"), "ca.per-host.test", factory.trustCertificateChain(null)[0]);

        X509Certificate dynamicAuthority = factory.trustCertificateChain(null)[0];
        assertThat(fromDynamicAuthority.getSerialNumber(), is(not(fromBundledAuthority.getSerialNumber())));
        assertThat(fromDynamicAuthority.getIssuerX500Principal(), is(dynamicAuthority.getSubjectX500Principal()));
        fromDynamicAuthority.verify(dynamicAuthority.getPublicKey());
        assertThat(dnsNames(fromDynamicAuthority), contains("ca.per-host.test"));
        assertThat(factory.hostServerSslContextCount(), is(1));
    }

    static List<String> dnsNames(X509Certificate certificate) throws Exception {
        List<String> dnsNames = new ArrayList<>();
        Collection<List<?>> subjectAlternativeNames = certificate.getSubjectAlternativeNames();
        if (subjectAlternativeNames != null) {
            for (List<?> subjectAlternativeName : subjectAlternativeNames) {
                if (Integer.valueOf(GENERAL_NAME_DNS).equals(subjectAlternativeName.get(0))) {
                    dnsNames.add((String) subjectAlternativeName.get(1));
                }
            }
        }
        return dnsNames;
    }
}
