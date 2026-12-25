package org.mockserver.netty.http3;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Opens something that binds ports again until its ports are distinct, for a test that masks ports by number.
 * <p>
 * TCP and UDP number their ports separately, so the OS can give a TCP listener and a UDP socket the same number.
 * Each rejected candidate is held open until a candidate is accepted, so the OS cannot hand out the same numbers again.
 */
final class DistinctPorts {

    static final int ATTEMPTS = 5;

    private DistinctPorts() {
    }

    /**
     * @param open     opens a candidate
     * @param distinct whether a candidate's ports differ from each other and from the ports the test already holds
     * @param close    closes a rejected candidate
     * @return the first candidate whose ports are distinct; every rejected candidate has been closed
     */
    static <T> T openWithDistinctPorts(Callable<T> open, Predicate<T> distinct, Consumer<T> close) throws Exception {
        List<T> rejected = new ArrayList<>();
        try {
            for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
                T candidate = open.call();
                if (distinct.test(candidate)) {
                    return candidate;
                }
                rejected.add(candidate);
            }
            throw new AssertionError("each of " + ATTEMPTS + " candidates shared a port number with another port of the test");
        } finally {
            rejected.forEach(close);
        }
    }
}
