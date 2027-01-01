package org.mockserver.openapi.examples;

import net.datafaker.Faker;
import net.datafaker.shaded.curiousoddman.rgxgen.RgxGen;
import org.apache.commons.lang3.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Generates realistic, schema/format-aware example values using Datafaker with a fixed seed
 * for deterministic output. Used by {@link ExampleBuilder} when the
 * {@code generateRealisticExampleValues} configuration flag is enabled.
 */
public class SampleDataGenerator {

    static final long FIXED_SEED = 42L;

    static final long UNSUPPORTED_PATTERN = -1L;
    private static final int MAX_CACHED_PATTERNS = 512;
    private static final int MAX_CACHED_PATTERN_LENGTH = 1024;
    private static final Map<String, Long> PATTERN_LENGTH_BOUNDS = new ConcurrentHashMap<>();
    private static final Map<String, Long> PATTERN_GENERATION_WORK = new ConcurrentHashMap<>();
    /** the most nodes generating one string may visit: a few per character of the largest value a run allows */
    static final long MAX_GENERATION_WORK = 4 * GenerationBudget.DEFAULT_MAX_CHARACTERS;
    // for tests only, per thread so no other thread's work is counted: generations refused for their work
    private static final ThreadLocal<long[]> COUNTS = ThreadLocal.withInitial(() -> new long[1]);

    private final Faker faker;
    private final Random random;

    public SampleDataGenerator() {
        this(FIXED_SEED);
    }

    public SampleDataGenerator(long seed) {
        this.random = new Random(seed);
        this.faker = new Faker(random);
    }

    /**
     * Restarts the generator's sequence, so it produces what {@code new SampleDataGenerator(seed)} would, without
     * allocating a new {@link Faker}.
     */
    void reseed(long seed) {
        random.setSeed(seed);
    }

    // --- String formats ---

    public String email() {
        return faker.internet().emailAddress();
    }

    public String uuid() {
        // Use the seeded Random to generate a deterministic UUID
        long mostSig = random.nextLong();
        long leastSig = random.nextLong();
        // Set version 4 and variant bits
        mostSig = (mostSig & 0xFFFFFFFFFFFF0FFFL) | 0x0000000000004000L;
        leastSig = (leastSig & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new java.util.UUID(mostSig, leastSig).toString();
    }

    public String dateString() {
        LocalDate date = LocalDate.of(
            2020 + random.nextInt(5),
            1 + random.nextInt(12),
            1 + random.nextInt(28)
        );
        return date.format(DateTimeFormatter.ISO_LOCAL_DATE);
    }

    public String dateTimeString() {
        LocalDate date = LocalDate.of(
            2020 + random.nextInt(5),
            1 + random.nextInt(12),
            1 + random.nextInt(28)
        );
        OffsetDateTime dateTime = date.atTime(
            random.nextInt(24),
            random.nextInt(60),
            random.nextInt(60)
        ).atOffset(ZoneOffset.UTC);
        return dateTime.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    /**
     * Generates a valid {@code HH:mm:ss}-style time value for the {@code time} string format.
     */
    public String timeString() {
        return String.format(
            "%02d:%02d:%02d",
            random.nextInt(24),
            random.nextInt(60),
            random.nextInt(60)
        );
    }

    /**
     * Generates a string matching the supplied regular expression, reusing Datafaker's
     * seeded regex generator so output stays deterministic. Returns {@code null} if the
     * pattern cannot be generated from (the caller falls back to its default behaviour).
     */
    public String regexify(String pattern) {
        return regexify(pattern, GenerationBudget.DEFAULT_MAX_CHARACTERS);
    }

    /**
     * As {@link #regexify(String)}, but first bounds the length of anything the pattern can generate
     * and throws {@link GeneratedExampleTooLargeException}, without generating, when that bound is
     * above {@code maxCharacters}; returns {@code null} when generating would visit more than
     * {@link #MAX_GENERATION_WORK} nodes of the pattern (see {@link RegexGenerationWork}).
     */
    public String regexify(String pattern, long maxCharacters) {
        if (pattern == null || pattern.isEmpty()) {
            return null;
        }
        long maxLength = patternLengthBound(pattern);
        if (maxLength == UNSUPPORTED_PATTERN) {
            return null;
        }
        if (maxLength > maxCharacters) {
            throw new GeneratedExampleTooLargeException("generated example would be too large, the pattern \"" + StringUtils.abbreviate(pattern, 100) + "\" can generate "
                + (maxLength == RegexLengthBound.UNBOUNDED ? "an unbounded number of" : "up to " + maxLength)
                + " characters, which exceeds the remaining limit of " + maxCharacters + " characters");
        }
        if (generationWork(pattern) > MAX_GENERATION_WORK) {
            // RgxGen runs every counted repeat in full, so nested repeats of an empty group loop without generating
            COUNTS.get()[0]++;
            return null;
        }
        try {
            // also catch StackOverflowError: RgxGen recurses on deeply nested patterns and that is an
            // Error, not a RuntimeException. Broader Throwable is NOT caught, so OutOfMemoryError still
            // propagates. Either way the caller falls back to its default behaviour.
            return faker.regexify(pattern);
        } catch (RuntimeException | StackOverflowError unsupportedPattern) {
            return null;
        }
    }

    /** for tests: @return how many times this thread has refused to generate a pattern over {@link #MAX_GENERATION_WORK} */
    static long generationsRefused() {
        return COUNTS.get()[0];
    }

    /**
     * @return the longest string RgxGen (Datafaker's regex generator) can generate for {@code pattern},
     * or {@link #UNSUPPORTED_PATTERN} when RgxGen cannot parse it; cached because the same few patterns
     * are generated on every request
     */
    static long patternLengthBound(String pattern) {
        Long cached = PATTERN_LENGTH_BOUNDS.get(pattern);
        if (cached != null) {
            return cached;
        }
        long bound;
        try {
            bound = RegexLengthBound.maxLength(RgxGen.parse(pattern));
        } catch (RuntimeException | StackOverflowError unsupportedPattern) {
            bound = UNSUPPORTED_PATTERN;
        }
        if (pattern.length() <= MAX_CACHED_PATTERN_LENGTH) {
            if (PATTERN_LENGTH_BOUNDS.size() >= MAX_CACHED_PATTERNS) {
                PATTERN_LENGTH_BOUNDS.clear();
            }
            PATTERN_LENGTH_BOUNDS.put(pattern, bound);
        }
        return bound;
    }

    /**
     * @return the nodes RgxGen can visit to generate one string for {@code pattern}, or {@link Long#MAX_VALUE}
     * when it cannot parse it; cached like {@link #patternLengthBound}
     */
    static long generationWork(String pattern) {
        Long cached = PATTERN_GENERATION_WORK.get(pattern);
        if (cached != null) {
            return cached;
        }
        long work;
        try {
            work = RegexGenerationWork.of(RgxGen.parse(pattern));
        } catch (RuntimeException | StackOverflowError unsupportedPattern) {
            work = Long.MAX_VALUE;
        }
        if (pattern.length() <= MAX_CACHED_PATTERN_LENGTH) {
            if (PATTERN_GENERATION_WORK.size() >= MAX_CACHED_PATTERNS) {
                PATTERN_GENERATION_WORK.clear();
            }
            PATTERN_GENERATION_WORK.put(pattern, work);
        }
        return work;
    }

    public String uri() {
        return faker.internet().url();
    }

    public String hostname() {
        return faker.internet().domainName();
    }

    public String ipv4() {
        return faker.internet().ipV4Address();
    }

    public String ipv6() {
        return faker.internet().ipV6Address();
    }

    public String byteString() {
        byte[] bytes = new byte[12];
        random.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    public String password() {
        return faker.credentials().password(8, 16, true, true, true);
    }

    public String string() {
        return faker.lorem().word();
    }

    public String stringWithConstraints(Integer minLength, Integer maxLength) {
        return stringWithConstraints(minLength, maxLength, GenerationBudget.DEFAULT_MAX_CHARACTERS);
    }

    /**
     * As {@link #stringWithConstraints(Integer, Integer)}, but never builds a string longer than
     * {@code maxCharacters}: a larger {@code maxLength} is clamped to it before the length is drawn,
     * and a {@code minLength} above it throws {@link GeneratedExampleTooLargeException}.
     */
    public String stringWithConstraints(Integer minLength, Integer maxLength, long maxCharacters) {
        int min = minLength != null ? minLength : 1;
        int max = maxLength != null ? maxLength : Math.max(min, 20);
        if (max < min) {
            max = min;
        }
        if (min > maxCharacters) {
            throw new GeneratedExampleTooLargeException("generated example would be too large, a minLength of " + min + " exceeds the remaining limit of " + maxCharacters + " characters");
        }
        if (max > maxCharacters) {
            max = (int) maxCharacters;
        }
        int targetLength = min + (max > min ? random.nextInt(max - min + 1) : 0);
        StringBuilder sb = new StringBuilder();
        while (sb.length() < targetLength) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(faker.lorem().word());
        }
        String result = sb.toString();
        if (result.length() > max) {
            result = result.substring(0, max);
        }
        if (result.length() < min) {
            // pad with characters if the word generator didn't produce enough
            result = StringUtils.rightPad(result, min, 'a');
        }
        return result;
    }

    // --- Numeric types ---

    /**
     * A random int in {@code [minimum, maximum]}, by default {@code [0, 1000]}; with only a
     * {@code maximum} below 0 the range is the 1000 values up to it, so the value never passes the bound.
     */
    public int integer(BigDecimal minimum, BigDecimal maximum) {
        long max = maximum != null ? clamp(maximum, Integer.MIN_VALUE, Integer.MAX_VALUE) : 1000;
        long min = minimum != null ? clamp(minimum, Integer.MIN_VALUE, Integer.MAX_VALUE) : (max < 0 ? Math.max((long) Integer.MIN_VALUE, max - 1000) : 0);
        if (max <= min) {
            return (int) min;
        }
        long range = max - min + 1;
        if (range <= Integer.MAX_VALUE) {
            return (int) (min + random.nextInt((int) range));
        }
        return (int) (min + Math.floorMod(random.nextLong(), range));
    }

    /**
     * A random long in {@code [minimum, maximum]}, by default {@code [0, 10000]}; with only a
     * {@code maximum} below 0 the range is the 10000 values up to it.
     */
    public long longValue(BigDecimal minimum, BigDecimal maximum) {
        long max = maximum != null ? clamp(maximum, Long.MIN_VALUE, Long.MAX_VALUE) : 10000L;
        long min = minimum != null ? clamp(minimum, Long.MIN_VALUE, Long.MAX_VALUE) : (max < 0 ? (max < Long.MIN_VALUE + 10000L ? Long.MIN_VALUE : max - 10000L) : 0L);
        if (max <= min) {
            return min;
        }
        long value = min + ((long) (random.nextDouble() * (max - min + 1)));
        // the double product overflows, or rounds past max, for a range near the long range
        return value < min || value > max ? min : value;
    }

    public float floatValue(BigDecimal minimum, BigDecimal maximum) {
        float max = maximum != null ? maximum.floatValue() : 100.0f;
        float min = minimum != null ? minimum.floatValue() : (max < 0 ? max - 100.0f : 0.0f);
        if (max <= min) {
            return min;
        }
        float value = min + random.nextFloat() * (max - min);
        return within(BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP), minimum, maximum).floatValue();
    }

    public double doubleValue(BigDecimal minimum, BigDecimal maximum) {
        double max = maximum != null ? maximum.doubleValue() : 1000.0;
        double min = minimum != null ? minimum.doubleValue() : (max < 0 ? max - 1000.0 : 0.0);
        if (max <= min) {
            return min;
        }
        double value = min + random.nextDouble() * (max - min);
        return within(BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP), minimum, maximum).doubleValue();
    }

    public BigDecimal decimal(BigDecimal minimum, BigDecimal maximum) {
        double max = maximum != null ? maximum.doubleValue() : 1000.0;
        double min = minimum != null ? minimum.doubleValue() : (max < 0 ? max - 1000.0 : 0.0);
        if (max <= min) {
            return within(BigDecimal.valueOf(min).setScale(2, RoundingMode.HALF_UP), minimum, maximum);
        }
        double value = min + random.nextDouble() * (max - min);
        return within(BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP), minimum, maximum);
    }

    private static long clamp(BigDecimal value, long lowest, long highest) {
        if (value.compareTo(BigDecimal.valueOf(highest)) > 0) {
            return highest;
        }
        if (value.compareTo(BigDecimal.valueOf(lowest)) < 0) {
            return lowest;
        }
        return value.longValue();
    }

    /**
     * @return {@code value}, or the bound it was rounded past to two decimal places
     */
    private static BigDecimal within(BigDecimal value, BigDecimal minimum, BigDecimal maximum) {
        if (maximum != null && value.compareTo(maximum) > 0) {
            return maximum;
        }
        if (minimum != null && value.compareTo(minimum) < 0) {
            return minimum;
        }
        return value;
    }

    // --- Boolean ---

    public boolean booleanValue() {
        return random.nextBoolean();
    }
}
