package org.mockserver.netty;

import io.netty.channel.unix.Errors;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.junit.Test;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.StartupErrors;
import org.mockserver.socket.NettyTransport;
import org.mockserver.socket.PortFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertThrows;

/**
 * A real bind of a port another socket holds, on whichever transport this platform uses: epoll on Linux reports it as
 * Netty's {@code NativeIoException}, not a {@code BindException}, and must still be reported as the port in use.
 */
public class MockServerBindFailureReportTest {

    @Test
    public void shouldReportAPortAnotherSocketHoldsAsInUseOnThisPlatformsTransport() throws Exception {
        try (ServerSocket held = new ServerSocket()) {
            held.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), PortFactory.findFreePort()));
            int port = held.getLocalPort();

            Throwable failure = assertThrows(Throwable.class, () -> new MockServer(port).stop());
            MockServerError error = StartupErrors.describe(failure);

            assertThat(error.text(), error.getKind(), is(ErrorKind.PORT_IN_USE));
            assertThat(error.getMessage(), is("MockServer could not start: port " + port + " is already in use"));
            assertThat(error.text(), containsString("setting: serverPort=" + port));
            assertThat(error.text(), not(containsString("report the problem")));
            if (NettyTransport.isEpollAvailable()) {
                assertThat("the epoll transport's own exception was the one classified", ExceptionUtils.indexOfType(failure, Errors.NativeIoException.class), greaterThanOrEqualTo(0));
            }
        }
    }
}
