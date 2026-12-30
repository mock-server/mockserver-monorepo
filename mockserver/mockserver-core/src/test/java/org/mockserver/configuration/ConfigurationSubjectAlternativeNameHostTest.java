package org.mockserver.configuration;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.socket.tls.bouncycastle.BCKeyAndCertificateFactory;

import java.net.InetAddress;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * A host recorded as a Subject Alternative Name may carry a port, brackets or an IPv6 zone; an IPv6 address must
 * become an IP SAN whole, never a DNS SAN made of the text before its first colon.
 */
public class ConfigurationSubjectAlternativeNameHostTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private Configuration configuration;

    @Before
    public void setUp() {
        configuration = configuration()
            .dynamicallyCreateCertificateAuthorityCertificate(true)
            .directoryToSaveDynamicSSLCertificate(tempFolder.getRoot().getAbsolutePath())
            .sslCertificateDomainName("localhost");
        configuration.sslSubjectAlternativeNameDomains("localhost");
        configuration.sslSubjectAlternativeNameIps("127.0.0.1");
    }

    @Test
    public void shouldExtractHostFromEveryForm() {
        assertThat(Configuration.subjectAlternativeNameHost("[::1]:443"), equalTo("::1"));
        assertThat(Configuration.subjectAlternativeNameHost("[::1]"), equalTo("::1"));
        assertThat(Configuration.subjectAlternativeNameHost("[2001:db8::1]:8443"), equalTo("2001:db8::1"));
        assertThat(Configuration.subjectAlternativeNameHost("[fe80::1%25eth0]:443"), equalTo("fe80::1"));
        assertThat(Configuration.subjectAlternativeNameHost("::1"), equalTo("::1"));
        assertThat(Configuration.subjectAlternativeNameHost("2001:db8::1"), equalTo("2001:db8::1"));
        assertThat(Configuration.subjectAlternativeNameHost("fe80::1"), equalTo("fe80::1"));
        assertThat(Configuration.subjectAlternativeNameHost("fe80::1%eth0"), equalTo("fe80::1"));
        assertThat(Configuration.subjectAlternativeNameHost(" 2001:db8::1 "), equalTo("2001:db8::1"));
        assertThat(Configuration.subjectAlternativeNameHost("10.1.2.3"), equalTo("10.1.2.3"));
        assertThat(Configuration.subjectAlternativeNameHost("10.1.2.3:8080"), equalTo("10.1.2.3"));
        assertThat(Configuration.subjectAlternativeNameHost("example.com"), equalTo("example.com"));
        assertThat(Configuration.subjectAlternativeNameHost("example.com:443"), equalTo("example.com"));
        assertThat(Configuration.subjectAlternativeNameHost("::ffff:1.2.3.4"), equalTo("1.2.3.4"));
    }

    @Test
    public void shouldCanonicaliseAnIpv6Address() {
        assertThat(Configuration.subjectAlternativeNameHost("FE80::1"), equalTo("fe80::1"));
        assertThat(Configuration.subjectAlternativeNameHost("[2001:0DB8:0:0:0:0:0:1]:443"), equalTo("2001:db8::1"));

        // when
        configuration.addSubjectAlternativeName("FE80::1");
        configuration.addSubjectAlternativeName("fe80::1");
        configuration.addSubjectAlternativeName("[fe80:0:0:0:0:0:0:1]:443");

        // then - one entry, not three
        assertThat(configuration.sslSubjectAlternativeNameIps(), containsInAnyOrder("127.0.0.1", "fe80::1"));
    }

    @Test
    public void shouldLeaveAMalformedMultiColonValueWhole() {
        // not truncated at a colon or a '%', so the domain check rejects the whole value
        assertThat(Configuration.subjectAlternativeNameHost("a:b:c"), equalTo("a:b:c"));
        assertThat(Configuration.subjectAlternativeNameHost(":::"), equalTo(":::"));
        assertThat(Configuration.subjectAlternativeNameHost("[::1"), equalTo("[::1"));
        assertThat(Configuration.subjectAlternativeNameHost("example.com%x:1:2"), equalTo("example.com%x:1:2"));
        // only an IP address is written in brackets, so a bracketed name is not unwrapped
        assertThat(Configuration.subjectAlternativeNameHost("[example.com]:443"), equalTo("[example.com]:443"));
        assertThat(Configuration.subjectAlternativeNameHost("[1]"), equalTo("[1]"));
        assertThat(Configuration.subjectAlternativeNameHost("[a]b:c"), equalTo("[a]b:c"));

        // when
        configuration.addSubjectAlternativeName("a:b:c");
        configuration.addSubjectAlternativeName(":::");
        configuration.addSubjectAlternativeName("[::1");
        configuration.addSubjectAlternativeName("[example.com]:443");
        configuration.addSubjectAlternativeName("[1]");
        configuration.addSubjectAlternativeName("[a]b:c");

        // then - nothing added
        assertThat(configuration.sslSubjectAlternativeNameDomains(), containsInAnyOrder("localhost"));
        assertThat(configuration.sslSubjectAlternativeNameIps(), containsInAnyOrder("127.0.0.1"));
    }

    @Test
    public void shouldNotStripAPercentFromAValueThatIsNotAnIpAddress() {
        // when
        configuration.addSubjectAlternativeName("example.com%x:1:2");

        // then - not added as example.com
        assertThat(configuration.sslSubjectAlternativeNameDomains(), containsInAnyOrder("localhost"));
        assertThat(configuration.sslSubjectAlternativeNameIps(), containsInAnyOrder("127.0.0.1"));
    }

    @Test
    public void shouldRecordEveryIpv6FormAsAnIpSubjectAlternativeName() throws Exception {
        // when
        configuration.addSubjectAlternativeName("[::1]:443");
        configuration.addSubjectAlternativeName("[::2]");
        configuration.addSubjectAlternativeName("::3");
        configuration.addSubjectAlternativeName("2001:db8::1");
        configuration.addSubjectAlternativeName("fe80::1");
        configuration.addSubjectAlternativeName("fe80::2%eth0");
        configuration.addSubjectAlternativeName("[fe80::3%25eth0]:8443");
        configuration.addSubjectAlternativeName("10.1.2.3");
        configuration.addSubjectAlternativeName("10.1.2.4:8080");
        configuration.addSubjectAlternativeName("::ffff:10.1.2.5");

        // then - the recorded sets
        assertThat(configuration.sslSubjectAlternativeNameDomains(), containsInAnyOrder("localhost"));
        assertThat(addresses(configuration.sslSubjectAlternativeNameIps()), containsInAnyOrder(
            addresses("127.0.0.1", "::1", "::2", "::3", "2001:db8::1", "fe80::1", "fe80::2", "fe80::3", "10.1.2.3", "10.1.2.4", "10.1.2.5").toArray()
        ));

        // and - the generated certificate
        BCKeyAndCertificateFactory factory = new BCKeyAndCertificateFactory(configuration, new MockServerLogger());
        factory.buildAndSavePrivateKeyAndX509Certificate();
        Collection<List<?>> sans = factory.x509Certificate().getSubjectAlternativeNames();
        assertThat(sanValues(sans, 2), containsInAnyOrder("localhost"));
        assertThat(addresses(sanValues(sans, 7)), containsInAnyOrder(
            addresses("127.0.0.1", "::1", "::2", "::3", "2001:db8::1", "fe80::1", "fe80::2", "fe80::3", "10.1.2.3", "10.1.2.4", "10.1.2.5").toArray()
        ));
    }

    @Test
    public void shouldNotRecordADomainForAnIpv6Address() {
        // when
        configuration.addSubjectAlternativeName("2001:db8::1");
        configuration.addSubjectAlternativeName("[2001:db8::2]:443");

        // then - neither the address's leading group nor anything else becomes a DNS SAN
        assertThat(configuration.sslSubjectAlternativeNameDomains(), containsInAnyOrder("localhost"));
    }

    @Test
    public void shouldNotIssueAPerHostCertificateForAnIpv6Address() {
        // given
        configuration.maxPerHostCertificates(10);

        // then
        assertThat(configuration.perHostCertificateName("[::1]:443"), nullValue());
        assertThat(configuration.perHostCertificateName("2001:db8::1"), nullValue());
        assertThat(configuration.perHostCertificateName("fe80::1%eth0"), nullValue());
        assertThat(configuration.perHostCertificateName("10.1.2.3:8080"), nullValue());
        assertThat(configuration.perHostCertificateName("other.example.com:443"), equalTo("other.example.com"));
        assertThat(configuration.perHostCertificateName("[example.com]:443"), nullValue());
    }

    @Test
    public void shouldIgnoreABlankHost() {
        // when
        configuration.addSubjectAlternativeName(":443");
        configuration.addSubjectAlternativeName("[]:443");

        // then
        assertThat(configuration.sslSubjectAlternativeNameDomains(), containsInAnyOrder("localhost"));
        assertThat(configuration.sslSubjectAlternativeNameIps(), containsInAnyOrder("127.0.0.1"));
    }

    private static Set<String> sanValues(Collection<List<?>> sans, int type) {
        return sans.stream()
            .filter(san -> Integer.valueOf(type).equals(san.get(0)))
            .map(san -> (String) san.get(1))
            .collect(Collectors.toSet());
    }

    // compared as addresses, so the assertion does not depend on how the JDK spells an IPv6 address
    private static Set<InetAddress> addresses(Collection<String> ips) {
        return addresses(ips.toArray(new String[0]));
    }

    private static Set<InetAddress> addresses(String... ips) {
        Set<InetAddress> addresses = new HashSet<>();
        for (String ip : ips) {
            try {
                addresses.add(InetAddress.getByName(ip));
            } catch (Exception e) {
                throw new IllegalStateException("not an IP address: " + ip, e);
            }
        }
        return addresses;
    }
}
