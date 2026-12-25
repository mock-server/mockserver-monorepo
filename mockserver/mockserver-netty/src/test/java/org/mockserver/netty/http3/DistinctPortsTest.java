package org.mockserver.netty.http3;

import org.junit.Test;
import org.mockserver.testing.corpus.CorpusNormaliser;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.Assert.assertThrows;
import static org.mockserver.netty.http3.DistinctPorts.openWithDistinctPorts;

public class DistinctPortsTest {

    private static final String SERVER_PORT_LOG_FIELD = "\"port\" : 50123,\n";

    private static final class Ports {
        final int tcp;
        final int udp;

        Ports(int tcp, int udp) {
            this.tcp = tcp;
            this.udp = udp;
        }
    }

    private static String maskedServerPortField(Ports ports) {
        return new CorpusNormaliser()
            .ephemeralPort(ports.tcp, "<server-port>")
            .ephemeralPort(ports.udp, "<http3-port>")
            .normalise(SERVER_PORT_LOG_FIELD);
    }

    @Test
    public void portsTheOsNumberedAlikeAreNeverMasked() throws Exception {
        Ports collided = new Ports(50123, 50123);
        Iterator<Ports> started = List.of(collided, new Ports(50123, 50124)).iterator();
        List<Ports> closed = new ArrayList<>();

        Ports accepted = openWithDistinctPorts(started::next, ports -> ports.tcp != ports.udp, closed::add);

        assertThat(maskedServerPortField(accepted), is("\"port\" : <server-port>,\n"));
        assertThat(closed, contains(sameInstance(collided)));
        assertThrows(IllegalArgumentException.class, () -> maskedServerPortField(collided));
    }

    @Test
    public void acceptsTheFirstCandidateWhenItsPortsDiffer() throws Exception {
        Ports first = new Ports(50123, 50124);
        List<Ports> closed = new ArrayList<>();

        assertThat(openWithDistinctPorts(() -> first, ports -> ports.tcp != ports.udp, closed::add), is(sameInstance(first)));
        assertThat(closed, is(empty()));
    }

    @Test
    public void failsAndClosesEveryCandidateWhenNoneHasDistinctPorts() {
        List<Ports> closed = new ArrayList<>();

        AssertionError failed = assertThrows(AssertionError.class,
            () -> openWithDistinctPorts(() -> new Ports(50123, 50123), ports -> ports.tcp != ports.udp, closed::add));

        assertThat(failed.getMessage(), is("each of " + DistinctPorts.ATTEMPTS + " candidates shared a port number with another port of the test"));
        assertThat(closed, hasSize(DistinctPorts.ATTEMPTS));
    }
}
