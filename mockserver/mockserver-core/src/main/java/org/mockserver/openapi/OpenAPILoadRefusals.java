package org.mockserver.openapi;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

/**
 * Remembers, for {@link #REMEMBER_MILLIS} after it was made, each refusal of a spec load for using more CPU time than
 * {@code maxOpenAPILoadCpuSeconds} allowed, so a caller that asks for the same load under the same limit is refused at
 * once rather than spending that CPU time again; a caller with another limit loads the spec. No other failure is
 * remembered. An entry holds a digest of the spec, not its text, so at most {@link #MAX_REFUSALS} entries of a fixed
 * size are kept. Forgetting any spec stops each load then under way from recording or handing out a refusal.
 */
final class OpenAPILoadRefusals {

    static final int MAX_REFUSALS = 256;
    static final long REMEMBER_MILLIS = 60_000;

    private record Refusal(byte[] specDigest, Object restOfKey, long seconds, long expiresAtMillis) {
    }

    private final int maxRefusals;
    private final long rememberMillis;
    private final LongSupplier clock;
    // by the hash of the spec and the rest of its key, so a load whose hash no refusal has costs no digest
    private final Map<Integer, Refusal> refusals;
    // counts calls to forget, so a load under way when its spec is forgotten neither records nor hands out a refusal
    private volatile long forgets;

    OpenAPILoadRefusals() {
        this(MAX_REFUSALS, REMEMBER_MILLIS, () -> NANOSECONDS.toMillis(System.nanoTime()));
    }

    // the sizes and the monotonic clock, in milliseconds, are a test seam
    OpenAPILoadRefusals(int maxRefusals, long rememberMillis, LongSupplier clock) {
        this.maxRefusals = maxRefusals;
        this.rememberMillis = rememberMillis;
        this.clock = clock;
        this.refusals = new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, Refusal> eldest) {
                return size() > OpenAPILoadRefusals.this.maxRefusals;
            }
        };
    }

    /**
     * Runs {@code load}, unless a refusal of {@code spec} with {@code restOfKey} under {@code loadCpuSeconds} is
     * remembered: then it throws that refusal again.
     *
     * @param restOfKey what else the load's result depends on, compared with {@code equals}; it is kept with a refusal
     */
    <T> T load(String spec, Object restOfKey, long loadCpuSeconds, Supplier<T> load) {
        if (spec == null) {
            return load.get();
        }
        long forgetsAtStart = forgets;
        int hash = 31 * spec.hashCode() + restOfKey.hashCode();
        if (isRefused(hash, spec, restOfKey, loadCpuSeconds, forgetsAtStart)) {
            throw loadError(new OpenAPILoadCpuLimit.OutOfCpuTime(loadCpuSeconds));
        }
        try {
            return load.get();
        } catch (IllegalArgumentException failure) {
            if (failure.getCause() instanceof OpenAPILoadCpuLimit.OutOfCpuTime outOfCpuTime) {
                Refusal refusal = new Refusal(digest(spec), restOfKey, outOfCpuTime.seconds, clock.getAsLong() + rememberMillis);
                synchronized (this) {
                    if (forgets == forgetsAtStart) {
                        refusals.remove(hash);
                        refusals.put(hash, refusal);
                    }
                }
            }
            throw failure;
        }
    }

    static IllegalArgumentException loadError(OpenAPISpecTooLargeException tooLarge) {
        return new IllegalArgumentException(OpenAPIParser.OPEN_API_LOAD_ERROR + ", " + tooLarge.getMessage(), tooLarge);
    }

    private boolean isRefused(int hash, String spec, Object restOfKey, long loadCpuSeconds, long forgetsAtStart) {
        Refusal refusal;
        synchronized (this) {
            if (refusals.isEmpty()) {
                return false;
            }
            refusal = refusals.get(hash);
            if (refusal != null && refusal.expiresAtMillis() - clock.getAsLong() <= 0) {
                refusals.remove(hash, refusal);
                return false;
            }
        }
        return refusal != null
            && refusal.seconds() == loadCpuSeconds
            && Objects.equals(refusal.restOfKey(), restOfKey)
            && Arrays.equals(refusal.specDigest(), digest(spec))
            && forgets == forgetsAtStart;
    }

    /** Forgets each refusal of {@code spec}, whatever the rest of its key. */
    void forget(String spec) {
        synchronized (this) {
            if (refusals.isEmpty()) {
                forgets++;
                return;
            }
        }
        byte[] specDigest = digest(spec);
        synchronized (this) {
            forgets++;
            refusals.values().removeIf(refusal -> Arrays.equals(refusal.specDigest(), specDigest));
        }
    }

    synchronized int size() {
        return refusals.size();
    }

    // each character as two bytes, a chunk at a time, so a large spec is never copied whole
    private static byte[] digest(String spec) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
        byte[] chunk = new byte[8192];
        int at = 0;
        for (int index = 0; index < spec.length(); index++) {
            char character = spec.charAt(index);
            chunk[at++] = (byte) (character >>> 8);
            chunk[at++] = (byte) character;
            if (at == chunk.length) {
                digest.update(chunk, 0, at);
                at = 0;
            }
        }
        digest.update(chunk, 0, at);
        return digest.digest();
    }
}
