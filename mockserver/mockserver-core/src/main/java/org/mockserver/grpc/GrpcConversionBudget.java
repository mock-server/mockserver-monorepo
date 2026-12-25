package org.mockserver.grpc;

import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The limits on converting gRPC messages between protobuf and JSON.
 * <p>
 * Both limits are a multiple of the size converted (its protobuf bytes, or its JSON characters when
 * converting from JSON), so they grow linearly with it and never depend on the shape of the descriptor:
 * <ul>
 *   <li>the decoded size: an estimate, made before anything is decoded, of the memory the decoded message
 *       takes (each message, field and value weighted by what protobuf allocates for it, as its descriptor
 *       declares it, and every {@code google.protobuf.Any} counted again where its content is decoded), is
 *       limited to {@code maxGrpcConversionMemoryFactor} times the size; the
 *       protobuf bytes produced from JSON are limited to the same;</li>
 *   <li>the JSON produced from protobuf, indentation included, is limited to
 *       {@code maxGrpcConversionJsonFactor} times the size.</li>
 * </ul>
 * A size smaller than {@code maxGrpcMessageSize / 64} (64 KiB by default) is given the limits of that size,
 * so a small message is never refused for the fixed cost of a large descriptor. JSON longer than
 * {@code maxGrpcMessageSize × maxGrpcConversionJsonFactor} characters, the longest a message of the largest size
 * prints as, is given the limits of that length.
 * One conversion's decoded size is capped at an eighth of the maximum heap and its JSON at a sixteenth, and
 * the conversions in progress together at a quarter of it (see
 * {@link GrpcConversionReservation}). A type with long enum value names is given a JSON factor of at least
 * the longest name plus four, as each one-byte element of a packed enum prints as its name.
 * <p>
 * The messages of one request or response body share one budget, sized from the whole body, for the JSON
 * they produce together; the decoded size is limited per message, as each is released before the next.
 * Messages nest at most {@link #MAX_NESTING_DEPTH} levels deep, counted across the {@code Any} contents a
 * message carries, which protobuf would otherwise count afresh for each one.
 */
public final class GrpcConversionBudget {

    public static final long DEFAULT_MAX_MEMORY_FACTOR = 128;
    public static final long DEFAULT_MAX_JSON_FACTOR = 32;
    /**
     * protobuf's own default recursion limit, so a message that parses without an {@code Any} is unaffected
     */
    public static final int MAX_NESTING_DEPTH = 100;
    static final int SMALL_MESSAGE_DIVISOR = 64;
    static final int MEMORY_HEAP_DIVISOR = 8;
    static final int JSON_HEAP_DIVISOR = 16;
    static final int IN_FLIGHT_HEAP_DIVISOR = 4;
    // conversions below this share of the heap are not reserved, so the common case costs nothing
    static final int RESERVE_HEAP_DIVISOR = 128;
    // above this share a message is scanned for its estimate rather than reserving its per-type bound
    static final int SCAN_HEAP_DIVISOR = 32;
    /**
     * the bytes framing each message in a gRPC body, counted in the size of a body
     */
    static final int FRAME_PREFIX = 5;

    static final String MEMORY_FACTOR_PROPERTY = "maxGrpcConversionMemoryFactor";
    static final String JSON_FACTOR_PROPERTY = "maxGrpcConversionJsonFactor";
    static final String HEAP = "of the maximum heap";
    static final String MEMORY_HEAP_SHARE = "one-eighth " + HEAP;
    static final String JSON_HEAP_SHARE = "one-sixteenth " + HEAP;
    static final String IN_FLIGHT_HEAP_SHARE = "one-quarter " + HEAP;

    private static final long HEAP_CEILING = heapCeiling();
    private static final long HEAP_REGION = heapRegion();
    private static final AtomicLong HELD_JSON = new AtomicLong();
    // read for a conversion whose converter has no configuration of its own
    private static final Configuration PROPERTIES = Configuration.configuration();
    // the budget every message no larger than the smallest size basis shares, for the settings it was made with
    private static volatile GrpcConversionBudget smallMessageBudget;

    private final long heapCeiling;
    private final long maxGrpcMessageSize;
    private final long memoryFactor;
    private final long sizeBasis;
    private final long jsonFactor;
    private final long memoryLimit;
    private final long jsonLimit;
    private final boolean memoryCapped;
    private final boolean jsonCapped;

    GrpcConversionBudget(long size, long maxGrpcMessageSize, long memoryFactor, long jsonFactor) {
        this(size, maxGrpcMessageSize, memoryFactor, jsonFactor, HEAP_CEILING);
    }

    GrpcConversionBudget(long size, long maxGrpcMessageSize, long memoryFactor, long jsonFactor, long heapCeiling) {
        this.heapCeiling = heapCeiling;
        this.maxGrpcMessageSize = maxGrpcMessageSize;
        this.memoryFactor = memoryFactor;
        this.sizeBasis = Math.max(Math.max(size, maxGrpcMessageSize / SMALL_MESSAGE_DIVISOR), 1);
        this.jsonFactor = jsonFactor;
        long memory = saturatedMultiply(sizeBasis, memoryFactor);
        long memoryCeiling = Math.max(heapCeiling / MEMORY_HEAP_DIVISOR, 1);
        this.memoryLimit = Math.min(memory, memoryCeiling);
        this.memoryCapped = memory > memoryCeiling;
        long json = saturatedMultiply(sizeBasis, jsonFactor);
        long jsonCeiling = jsonCeiling(heapCeiling);
        this.jsonLimit = Math.min(json, jsonCeiling);
        this.jsonCapped = json > jsonCeiling;
    }

    private GrpcConversionBudget(GrpcConversionBudget budget, long jsonFactor) {
        this.heapCeiling = budget.heapCeiling;
        this.maxGrpcMessageSize = budget.maxGrpcMessageSize;
        this.memoryFactor = budget.memoryFactor;
        this.sizeBasis = budget.sizeBasis;
        this.jsonFactor = jsonFactor;
        this.memoryLimit = budget.memoryLimit;
        this.memoryCapped = budget.memoryCapped;
        long json = saturatedMultiply(sizeBasis, jsonFactor);
        long jsonCeiling = jsonCeiling(heapCeiling);
        this.jsonLimit = Math.min(json, jsonCeiling);
        this.jsonCapped = json > jsonCeiling;
    }

    private static long jsonCeiling(long heapCeiling) {
        return Math.max(heapCeiling / JSON_HEAP_DIVISOR, 1);
    }

    /**
     * The budget for one message of {@code size} bytes (or characters), read from {@code configuration},
     * or from the static properties when it is {@code null}.
     */
    public static GrpcConversionBudget forMessage(long size, Configuration configuration) {
        Configuration source = configuration != null ? configuration : PROPERTIES;
        return forMessage(size, source.maxGrpcMessageSize(), source.maxGrpcConversionMemoryFactor(), source.maxGrpcConversionJsonFactor());
    }

    private static GrpcConversionBudget forMessage(long size, long maxGrpcMessageSize, long memoryFactor, long jsonFactor) {
        if (size > maxGrpcMessageSize / SMALL_MESSAGE_DIVISOR) {
            return new GrpcConversionBudget(size, maxGrpcMessageSize, memoryFactor, jsonFactor);
        }
        GrpcConversionBudget shared = smallMessageBudget;
        if (shared == null || shared.maxGrpcMessageSize != maxGrpcMessageSize || shared.memoryFactor != memoryFactor || shared.jsonFactor != jsonFactor) {
            shared = new GrpcConversionBudget(size, maxGrpcMessageSize, memoryFactor, jsonFactor);
            smallMessageBudget = shared;
        }
        return shared;
    }

    /**
     * The budget for one message of JSON {@code characters} long, which is sized as if no longer than the
     * JSON a message of {@code maxGrpcMessageSize} bytes may print as.
     */
    public static GrpcConversionBudget forJson(long characters, Configuration configuration) {
        Configuration source = configuration != null ? configuration : PROPERTIES;
        long maxGrpcMessageSize = source.maxGrpcMessageSize();
        long jsonFactor = source.maxGrpcConversionJsonFactor();
        long longestJson = saturatedMultiply(Math.max(maxGrpcMessageSize, 1), jsonFactor);
        return forMessage(Math.min(characters, longestJson), maxGrpcMessageSize, source.maxGrpcConversionMemoryFactor(), jsonFactor);
    }

    /**
     * The budget for a message of {@code maxGrpcMessageSize} bytes, the largest one accepted.
     */
    public static GrpcConversionBudget forLargestMessage(Configuration configuration) {
        long maxGrpcMessageSize = (configuration != null ? configuration : PROPERTIES).maxGrpcMessageSize();
        return forMessage(maxGrpcMessageSize, configuration);
    }

    /**
     * Holds {@code characters} more of the JSON of inbound messages whose responses are still to be sent,
     * refusing it if the messages of one stream, which already hold {@code streamHeld}, or of all streams
     * together, would then hold more than the {@link #jsonLimit()} of this budget. What is held is given back
     * with {@link #releaseHeldJson}.
     */
    public void holdJson(long streamHeld, long characters) {
        if (streamHeld + characters > jsonLimit) {
            throw GrpcConversionLimitException.exceeded("JSON of gRPC messages awaiting their responses", jsonLimit, "characters", jsonLimitSource());
        }
        if (HELD_JSON.addAndGet(characters) > jsonLimit) {
            HELD_JSON.addAndGet(-characters);
            throw GrpcConversionLimitException.exceeded("JSON of gRPC messages of all streams awaiting their responses", jsonLimit, "characters", jsonLimitSource());
        }
    }

    public static void releaseHeldJson(long characters) {
        if (characters > 0) {
            HELD_JSON.addAndGet(-characters);
        }
    }

    static long heldJson() {
        return HELD_JSON.get();
    }

    /**
     * Whether this is the budget every small message shares while the settings it was made from hold.
     */
    boolean isShared() {
        return this == smallMessageBudget;
    }

    /**
     * This budget with a JSON factor of at least {@code jsonFactor}, for a type whose every byte can print as
     * that many characters (see {@link GrpcConversionCostModel#enumJsonPerByte}).
     */
    GrpcConversionBudget withJsonFactorOfAtLeast(long jsonFactor) {
        if (jsonFactor <= this.jsonFactor) {
            return this;
        }
        return new GrpcConversionBudget(this, jsonFactor);
    }

    /**
     * The most the decoded message is estimated to take, in bytes; also the most protobuf bytes a JSON
     * message may produce.
     */
    public long memoryLimit() {
        return memoryLimit;
    }

    /**
     * The most characters of JSON a protobuf message may produce.
     */
    public long jsonLimit() {
        return jsonLimit;
    }

    /**
     * What set {@link #memoryLimit()}: its property, or the share of the heap that capped it.
     */
    String memoryLimitSource() {
        return memoryCapped ? MEMORY_HEAP_SHARE : MEMORY_FACTOR_PROPERTY;
    }

    /**
     * What set {@link #jsonLimit()}: its property, or the share of the heap that capped it.
     */
    String jsonLimitSource() {
        return jsonCapped ? JSON_HEAP_SHARE : JSON_FACTOR_PROPERTY;
    }

    /**
     * The smallest decoded size, or bytes of JSON being built, that is reserved against
     * {@link #inFlightLimit()}.
     */
    long reserveThreshold() {
        return heapCeiling / RESERVE_HEAP_DIVISOR;
    }

    /**
     * The per-type bound above which a message is scanned for its estimate, which is then what it reserves;
     * a message whose bound is below it reserves the bound without being scanned.
     */
    long scanThreshold() {
        return heapCeiling / SCAN_HEAP_DIVISOR;
    }

    /**
     * The most the conversions in progress may hold reserved together, in bytes.
     */
    long inFlightLimit() {
        return Math.max(heapCeiling / IN_FLIGHT_HEAP_DIVISOR, 1);
    }

    long sizeBasis() {
        return sizeBasis;
    }

    /**
     * The heap an array of {@code bytes} takes: one of at least half a G1 region is given whole regions.
     */
    static long heapTaken(long bytes) {
        long region = HEAP_REGION;
        if (bytes < region / 2) {
            return bytes;
        }
        return saturatedMultiply((bytes + region - 1) / region, region);
    }

    /**
     * The size of the heap's regions, or {@link Long#MAX_VALUE} when large arrays are not given whole regions.
     */
    static long heapRegionSize() {
        return HEAP_REGION;
    }

    private static long heapRegion() {
        try {
            com.sun.management.HotSpotDiagnosticMXBean vm = java.lang.management.ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class);
            if (!Boolean.parseBoolean(vm.getVMOption("UseG1GC").getValue())) {
                // only G1 gives a large array whole regions
                return Long.MAX_VALUE;
            }
            long size = Long.parseLong(vm.getVMOption("G1HeapRegionSize").getValue());
            if (size > 0) {
                return size;
            }
        } catch (RuntimeException | LinkageError e) {
            // its regions are unknown: the largest G1 uses
        }
        return 32L << 20;
    }

    private static long heapCeiling() {
        long heapInKB = ConfigurationProperties.heapAvailableInKB();
        return heapInKB > 0 ? saturatedMultiply(heapInKB, 1024) : Long.MAX_VALUE;
    }

    static long saturatedMultiply(long a, long b) {
        long high = Math.multiplyHigh(a, b);
        long low = a * b;
        return (high == 0 && low >= 0) ? low : Long.MAX_VALUE;
    }
}
