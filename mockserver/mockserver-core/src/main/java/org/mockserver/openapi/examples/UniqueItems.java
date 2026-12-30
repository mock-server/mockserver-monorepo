package org.mockserver.openapi.examples;

import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.models.media.Schema;
import org.mockserver.openapi.examples.models.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

import static org.mockserver.formatting.StringFormatter.prefixWithoutSplittingSurrogatePair;

/**
 * Makes the items of a {@code uniqueItems} array distinct. The first repeated item seeds one sequence of
 * candidate values, and every repeated item takes the next candidate no item holds yet. The sequence never
 * restarts, and at most {@link #candidateLimit} candidates, accepted or rejected, are tried for the whole
 * array, so the work is linear in the number of items.
 */
final class UniqueItems {

    /** a sequence gives up after this many candidates in a row that the schema rejects */
    private static final int MAX_REJECTED_IN_A_ROW = 16;
    private static final String DIGITS = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final BigDecimal CENT = new BigDecimal("0.01");
    private static final int MAX_EMAIL_LOCAL_PART = 64;

    private UniqueItems() {
    }

    /** returned by {@link Candidates#next()} for a candidate the items schema rejects */
    static final Example REJECTED = new NullExample();

    /** the candidates of one sequence: each call tries one, giving {@link #REJECTED} or {@code null} once finished */
    interface Candidates {
        Example next();
    }

    static long candidateLimit(int items) {
        return 4L * items + 16;
    }

    /**
     * Replaces each item of {@code array} equal (as JSON) to an earlier one with the next candidate of the
     * sequence {@link #candidates} gives for the items schema. Items with no candidates, such as objects, and
     * those past the end of the sequence or the candidate limit stay as they are.
     *
     * @return how many candidates were tried, at most {@link #candidateLimit} of the item count
     */
    static long makeUnique(ArrayExample array, Schema<?> items) {
        return makeUnique(array, items, UnaryOperator.identity(), BoundedPattern.Reads.forRun());
    }

    /**
     * As {@link #makeUnique(ArrayExample, Schema)}, with {@code resolve} giving the schema a {@code $ref}
     * member of an {@code allOf} refers to, and the string candidates' pattern checks spending the character
     * reads in {@code patternReads}; the sequence ends when a check runs out of them
     */
    static long makeUnique(ArrayExample array, Schema<?> items, UnaryOperator<Schema<?>> resolve, BoundedPattern.Reads patternReads) {
        List<Example> values = array.getItems();
        if (values.size() < 2 || items == null) {
            return 0;
        }
        Set<JsonNode> seen = new HashSet<>(values.size() * 2);
        Candidates candidates = null;
        long limit = candidateLimit(values.size());
        long tried = 0;
        boolean finished = false;
        for (int index = 0; index < values.size() && !finished; index++) {
            Example item = values.get(index);
            JsonNode node = ExampleBuilder.exampleNode(item);
            if (node == null || seen.add(node)) {
                continue;
            }
            if (candidates == null) {
                candidates = candidates(item, items, resolve, patternReads);
            }
            while (true) {
                if (tried >= limit) {
                    finished = true;
                    break;
                }
                tried++;
                Example candidate = candidates.next();
                if (candidate == null) {
                    finished = true;
                    break;
                }
                if (candidate != REJECTED && seen.add(ExampleBuilder.exampleNode(candidate))) {
                    copyXml(item, candidate);
                    values.set(index, candidate);
                    break;
                }
            }
        }
        return tried;
    }

    static Candidates candidates(Example item, Schema<?> items) {
        return candidates(item, items, UnaryOperator.identity(), BoundedPattern.Reads.forRun());
    }

    private static Candidates candidates(Example item, Schema<?> items, UnaryOperator<Schema<?>> resolve, BoundedPattern.Reads patternReads) {
        List<?> members = ExampleBuilder.enumMembers(items);
        if (members != null && !members.isEmpty()) {
            return enumCandidates(members, items);
        }
        items = constraintsOf(items, resolve);
        if (items == null) {
            return () -> null;
        }
        if (item instanceof BooleanExample) {
            List<Example> both = List.of(new BooleanExample(true), new BooleanExample(false));
            int[] next = {0};
            return () -> next[0] < both.size() ? both.get(next[0]++) : null;
        }
        if (item instanceof StringExample stringExample && stringExample.getValue() != null) {
            return new StringCandidates(stringExample.getValue(), items, patternReads);
        }
        BigDecimal number = numberOf(item);
        if (number != null) {
            return new NumberCandidates(item, number, items);
        }
        return () -> null;
    }

    /**
     * @return the schema whose constraints a candidate must keep: {@code items} itself; for an {@code allOf},
     * the one schema among {@code items} and its members that has any constraint; {@code null} when that is
     * unknown, for a {@code oneOf} or {@code anyOf}, a nested composition, or constraints in several schemas
     */
    static Schema<?> constraintsOf(Schema<?> items, UnaryOperator<Schema<?>> resolve) {
        if (items.getOneOf() != null || items.getAnyOf() != null) {
            return null;
        }
        if (items.getAllOf() == null) {
            return items;
        }
        Schema<?> constrained = hasConstraints(items) ? items : null;
        for (Schema<?> member : items.getAllOf()) {
            Schema<?> resolved = member != null ? resolve.apply(member) : null;
            if (resolved == null || resolved.get$ref() != null || resolved.getAllOf() != null || resolved.getOneOf() != null || resolved.getAnyOf() != null) {
                return null;
            }
            if (hasConstraints(resolved)) {
                if (constrained != null) {
                    return null;
                }
                constrained = resolved;
            }
        }
        return constrained != null ? constrained : new Schema<>();
    }

    private static boolean hasConstraints(Schema<?> schema) {
        return schema.getFormat() != null || schema.getPattern() != null
            || schema.getMinLength() != null || schema.getMaxLength() != null
            || schema.getMinimum() != null || schema.getMaximum() != null || schema.getExclusiveMinimumValue() != null
            || schema.getExclusiveMaximumValue() != null || schema.getMultipleOf() != null
            || schema.getEnum() != null || schema.getConst() != null || schema.getNot() != null;
    }

    private static Candidates enumCandidates(List<?> members, Schema<?> items) {
        int[] next = {0};
        return () -> {
            while (next[0] < members.size()) {
                JsonNode member = ExampleBuilder.enumMemberNode(items, members.get(next[0]++));
                if (member != null) {
                    return ExampleBuilder.enumMemberExample(member, null);
                }
            }
            return null;
        };
    }

    private static BigDecimal numberOf(Example item) {
        if (item instanceof IntegerExample integerExample) {
            return BigDecimal.valueOf(integerExample.getValue());
        } else if (item instanceof LongExample longExample) {
            return BigDecimal.valueOf(longExample.getValue());
        } else if (item instanceof BigIntegerExample bigIntegerExample) {
            return new BigDecimal(bigIntegerExample.getValue());
        } else if (item instanceof DecimalExample decimalExample) {
            return decimalExample.getValue();
        } else if (item instanceof DoubleExample doubleExample) {
            return BigDecimal.valueOf(doubleExample.getValue());
        } else if (item instanceof FloatExample floatExample) {
            return new BigDecimal(Float.toString(floatExample.getValue()));
        }
        return null;
    }

    /**
     * {@code base + step}, {@code base - step}, {@code base + 2 * step} and so on within the bounds, for the
     * {@code multipleOf} step, else 1 and then, for a number, 0.01; a direction ends at its bound.
     */
    private static final class NumberCandidates implements Candidates {
        private final Example item;
        private final BigDecimal base;
        private final BigDecimal minimum;
        private final BigDecimal maximum;
        private final List<BigDecimal> steps;
        private int step;
        private long distance = 1;
        private boolean upward = true;
        private boolean upwardEnded;
        private boolean downwardEnded;

        NumberCandidates(Example item, BigDecimal base, Schema<?> items) {
            this.item = item;
            this.base = base;
            boolean integer = item instanceof IntegerExample || item instanceof LongExample || item instanceof BigIntegerExample;
            this.minimum = ExampleBuilder.effectiveMinimum(items, integer ? BigDecimal.ONE : CENT);
            this.maximum = ExampleBuilder.effectiveMaximum(items, integer ? BigDecimal.ONE : CENT);
            BigDecimal multipleOf = items.getMultipleOf();
            this.steps = multipleOf != null && multipleOf.signum() > 0
                ? List.of(integer ? ExampleConstraints.integerStep(multipleOf) : multipleOf)
                : integer ? List.of(BigDecimal.ONE) : List.of(BigDecimal.ONE, CENT);
        }

        @Override
        public Example next() {
            while (step < steps.size()) {
                if (upwardEnded && downwardEnded) {
                    step++;
                    distance = 1;
                    upward = true;
                    upwardEnded = false;
                    downwardEnded = false;
                    continue;
                }
                boolean up = upward;
                upward = !upward;
                if (up ? upwardEnded : downwardEnded) {
                    if (!up) {
                        distance++;
                    }
                    continue;
                }
                BigDecimal offset = steps.get(step).multiply(BigDecimal.valueOf(distance));
                BigDecimal candidate = up ? base.add(offset) : base.subtract(offset);
                if (!up) {
                    distance++;
                }
                Example example = (up ? maximum == null || candidate.compareTo(maximum) <= 0 : minimum == null || candidate.compareTo(minimum) >= 0) ? numberLike(candidate) : null;
                if (example == null) {
                    if (up) {
                        upwardEnded = true;
                    } else {
                        downwardEnded = true;
                    }
                } else {
                    return example;
                }
            }
            return null;
        }

        private Example numberLike(BigDecimal value) {
            try {
                if (item instanceof IntegerExample) {
                    return new IntegerExample(value.intValueExact());
                } else if (item instanceof LongExample) {
                    return new LongExample(value.longValueExact());
                } else if (item instanceof BigIntegerExample) {
                    return new BigIntegerExample(value.toBigIntegerExact());
                } else if (item instanceof DoubleExample) {
                    return new DoubleExample(value.doubleValue());
                } else if (item instanceof FloatExample) {
                    return new FloatExample(value.floatValue());
                }
                return new DecimalExample(value);
            } catch (ArithmeticException outOfRange) {
                return null;
            }
        }
    }

    /**
     * Variant {@code 1, 2, 3...} of the base string, kept only when it fits the length bounds, the format and
     * the pattern; see {@link #variant}.
     */
    private static final class StringCandidates implements Candidates {
        private final String base;
        private final String format;
        private final Integer minLength;
        private final Integer maxLength;
        private final BoundedPattern.Compiled pattern;
        private long variant = 1;
        private final BoundedPattern.Reads patternReads;
        private int rejectedInARow;
        private boolean finished;

        StringCandidates(String base, Schema<?> items, BoundedPattern.Reads patternReads) {
            this.base = base;
            this.format = items.getFormat();
            this.minLength = items.getMinLength();
            this.maxLength = items.getMaxLength();
            this.pattern = items.getPattern() != null ? BoundedPattern.compile(items.getPattern()) : null;
            this.patternReads = patternReads;
        }

        @Override
        public Example next() {
            if (finished || rejectedInARow >= MAX_REJECTED_IN_A_ROW || variant == Long.MAX_VALUE) {
                finished = true;
                return null;
            }
            String candidate;
            Boolean accepted;
            try {
                candidate = variant(base, format, variant++, maxLength);
                accepted = candidate != null
                    && (minLength == null || codePoints(candidate) >= minLength) && (maxLength == null || codePoints(candidate) <= maxLength)
                    && !Boolean.FALSE.equals(ExampleConstraints.satisfiesFormat(format, candidate))
                    ? (pattern == null ? Boolean.TRUE : BoundedPattern.find(pattern, candidate, patternReads))
                    : Boolean.FALSE;
            } catch (NumberFormatException | DateTimeParseException notTheFormat) {
                finished = true;
                return null;
            }
            if (accepted == null) {
                // the pattern check ran out of reads or stack: end the sequence rather than spend more on it
                finished = true;
                return null;
            }
            if (!accepted) {
                rejectedInARow++;
                return REJECTED;
            }
            rejectedInARow = 0;
            return new StringExample(candidate);
        }
    }

    /**
     * @return variant {@code n} of {@code value} for its {@code format}: the next day of a date, the next id of
     * a uuid, the next address of an ipv4 or ipv6 (in the last two octets or the last group), {@code hN.} before
     * a hostname, {@code /N} after a uri, and for an email or plain text {@code N} appended, or written over the
     * end (of the local part) in digits and letters when {@code maxLength} leaves no room; {@code null} when the
     * format has no variants or {@code n} is past them
     */
    static String variant(String value, String format, long n, Integer maxLength) {
        if (format != null) {
            switch (format) {
                case "date":
                    return LocalDate.parse(value).plusDays(n).toString();
                case "date-time":
                    return OffsetDateTime.parse(value).plusDays(n).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                case "uuid":
                    return value.length() == 36 ? value.substring(0, 24) + String.format("%012x", (Long.parseLong(value.substring(24), 16) + n) & 0xFFFFFFFFFFFFL) : null;
                case "ipv4":
                    return ipv4Variant(value, n);
                case "ipv6":
                    return ipv6Variant(value, n);
                case "hostname":
                    return "h" + n + "." + value;
                case "uri":
                    return value + (value.endsWith("/") ? "" : "/") + n;
                case "email":
                    int at = value.lastIndexOf('@');
                    if (at <= 0) {
                        return null;
                    }
                    // maxLength counts code points, and the validator counts the local part's limit in UTF-16 characters
                    Integer maxLocal = maxLength == null ? null : maxLength - value.codePointCount(at, value.length());
                    String local = textVariant(value.substring(0, at), n, maxLocal, MAX_EMAIL_LOCAL_PART);
                    return local != null ? local + value.substring(at) : null;
                default:
                    if (ExampleConstraints.isFixedShape(format)) {
                        return null;
                    }
            }
        }
        return textVariant(value, n, maxLength, Integer.MAX_VALUE);
    }

    /**
     * @return {@code value} with {@code n} appended, or written over its end, in at most {@code maxLength} code
     * points and {@code maxCharacters} UTF-16 characters, never cutting a surrogate pair; or {@code null}
     */
    private static String textVariant(String value, long n, Integer maxLength, int maxCharacters) {
        String appended = value + n;
        if ((maxLength == null || codePoints(appended) <= maxLength) && appended.length() <= maxCharacters) {
            return appended;
        }
        String digits = digits(n);
        int keep = Math.min(codePoints(value), maxLength == null ? Integer.MAX_VALUE : maxLength) - digits.length();
        if (keep < 0 || maxCharacters < digits.length()) {
            return null;
        }
        return prefixWithoutSplittingSurrogatePair(value.substring(0, value.offsetByCodePoints(0, keep)), maxCharacters - digits.length()) + digits;
    }

    private static int codePoints(String value) {
        return value.codePointCount(0, value.length());
    }

    private static String digits(long n) {
        StringBuilder digits = new StringBuilder();
        long remaining = n;
        do {
            digits.insert(0, DIGITS.charAt((int) (remaining % DIGITS.length())));
            remaining /= DIGITS.length();
        } while (remaining > 0);
        return digits.toString();
    }

    private static String ipv4Variant(String value, long n) {
        String[] octets = value.split("\\.");
        if (octets.length != 4) {
            return null;
        }
        long address = Long.parseLong(octets[2]) * 256 + Long.parseLong(octets[3]) + n;
        return address < 65536 ? octets[0] + "." + octets[1] + "." + (address / 256) + "." + (address % 256) : null;
    }

    private static String ipv6Variant(String value, long n) {
        int colon = value.lastIndexOf(':');
        String last = value.substring(colon + 1);
        if (colon < 0 || last.indexOf('.') >= 0) {
            return null;
        }
        long group = (last.isEmpty() ? 0 : Long.parseLong(last, 16)) + n;
        return group <= 0xFFFF ? value.substring(0, colon + 1) + Long.toHexString(group) : null;
    }

    private static void copyXml(Example from, Example to) {
        to.setName(from.getName());
        to.setNamespace(from.getNamespace());
        to.setPrefix(from.getPrefix());
        to.setAttribute(from.getAttribute());
        to.setWrapped(from.getWrapped());
        to.setWrappedName(from.getWrappedName());
    }
}
