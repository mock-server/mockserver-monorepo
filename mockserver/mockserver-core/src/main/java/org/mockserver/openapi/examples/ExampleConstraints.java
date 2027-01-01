package org.mockserver.openapi.examples;

import io.swagger.v3.oas.models.media.Schema;
import org.apache.commons.lang3.StringUtils;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

import static org.mockserver.formatting.StringFormatter.prefixWithoutSplittingSurrogatePair;

/**
 * Brings a generated value within the schema constraints its generator does not honour itself: length
 * bounds on placeholder and format values, {@code multipleOf}, a {@code pattern} beside a {@code format},
 * {@code uniqueItems} and {@code maxProperties}. Each method returns its input when it already satisfies the
 * schema, so a schema without these constraints keeps the example it always had, and none draws a random value.
 */
final class ExampleConstraints {

    private static final Pattern UUID_TEXT = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern IPV4 = Pattern.compile("^((25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])\\.){3}(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])$");
    private static final Pattern HEXTET = Pattern.compile("^[0-9a-fA-F]{1,4}$");
    private static final Pattern HOSTNAME = Pattern.compile("^(?=.{1,253}$)[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$");
    /** formats whose value a padded or cut placeholder would break, and that no length fit is tried for */
    private static final Set<String> FIXED_SHAPE_FORMATS = Set.of("date", "date-time", "time", "uuid", "byte", "duration",
        "uri-reference", "iri", "iri-reference", "uri-template", "json-pointer", "relative-json-pointer", "regex", "idn-email", "idn-hostname");
    private static final int MAX_EMAIL_LOCAL_PART = 64;
    private static final int MAX_EMAIL = 320;
    private static final int MAX_DATE = 16;
    private static final int MAX_DATE_TIME = 64;
    private static final int MAX_IPV4 = 15;
    private static final int MAX_IPV6 = 45;
    private static final int MAX_HOSTNAME = 253;
    private static final int MAX_LABEL = 63;

    private ExampleConstraints() {
    }

    static boolean isFixedShape(String format) {
        return FIXED_SHAPE_FORMATS.contains(format);
    }

    /**
     * @return the placeholder for a string {@code format} whose value the validator checks, or {@code null}
     */
    static String formatSample(String format) {
        if (format == null) {
            return null;
        }
        return switch (format) {
            case "date" -> ExampleBuilder.SAMPLE_DATE_PROPERTY_VALUE;
            case "date-time" -> ExampleBuilder.SAMPLE_DATETIME_PROPERTY_VALUE;
            case "email" -> ExampleBuilder.SAMPLE_EMAIL_PROPERTY_VALUE;
            case "uuid" -> ExampleBuilder.SAMPLE_UUID_PROPERTY_VALUE;
            case "uri" -> ExampleBuilder.SAMPLE_URI_PROPERTY_VALUE;
            case "hostname" -> ExampleBuilder.SAMPLE_HOSTNAME_PROPERTY_VALUE;
            case "ipv4" -> ExampleBuilder.SAMPLE_IPV4_PROPERTY_VALUE;
            case "ipv6" -> ExampleBuilder.SAMPLE_IPV6_PROPERTY_VALUE;
            default -> null;
        };
    }

    // --- strings ---

    /**
     * @return {@code value} when its length is within {@code minLength} and {@code maxLength}, else a value of
     * the nearest allowed length that keeps the {@code format}: plain text is padded with {@code a} or cut,
     * and an {@code email}, {@code hostname} or {@code uri} is rebuilt at that length. A format of fixed shape,
     * such as {@code uuid}, or bounds no value of the format can meet, keep {@code value}.
     * @throws GeneratedExampleTooLargeException when {@code minLength} is above what is left of the budget
     */
    static String fitLength(String value, String format, Integer minLength, Integer maxLength, GenerationBudget budget) {
        if (value == null || (minLength == null && maxLength == null)) {
            return value;
        }
        int length = value.codePointCount(0, value.length());
        boolean tooShort = minLength != null && length < minLength;
        boolean tooLong = maxLength != null && length > maxLength;
        if (!tooShort && !tooLong || (minLength != null && maxLength != null && minLength > maxLength)) {
            return value;
        }
        int target = tooShort ? minLength : Math.max(maxLength, 0);
        if (target > budget.remainingCharacters()) {
            throw new GeneratedExampleTooLargeException("generated example would be too large, a minLength of " + target + " exceeds the remaining limit of " + budget.remainingCharacters() + " characters");
        }
        String fitted;
        if (format == null || "password".equals(format) || (!FIXED_SHAPE_FORMATS.contains(format) && formatSample(format) == null)) {
            fitted = tooShort ? StringUtils.rightPad(value, value.length() + target - length, 'a') : value.substring(0, value.offsetByCodePoints(0, target));
        } else {
            fitted = switch (format) {
                case "email" -> emailOfLength(target, value.lastIndexOf('@') > 0 ? value.substring(0, value.lastIndexOf('@')) : "");
                case "hostname" -> hostnameOfLength(target);
                case "uri" -> uriOfLength(value, length, target);
                case "ipv4" -> ipv4OfLength(target);
                case "ipv6" -> ipv6OfLength(target);
                default -> null;
            };
        }
        return fitted != null ? fitted : value;
    }

    /**
     * @return an address such as {@code aaaaa@a.co} of exactly {@code length} characters, or {@code null}
     */
    static String emailOfLength(int length) {
        return emailOfLength(length, "");
    }

    /**
     * @return an address of exactly {@code length} code points whose local part starts as {@code localPart} does,
     * cut or padded with {@code a}, at domain {@code a.co} or longer, such as {@code some_@a.co}; or {@code null}.
     * The local part keeps at most 64 UTF-16 characters, as the validator counts them, and is never cut inside a
     * surrogate pair; the domain makes up the rest of the length.
     */
    static String emailOfLength(int length, String localPart) {
        if (length < 6) {
            return null;
        }
        int maxLocalCodePoints = length - 5;
        String local = localPart.codePointCount(0, localPart.length()) > maxLocalCodePoints ? localPart.substring(0, localPart.offsetByCodePoints(0, maxLocalCodePoints)) : localPart;
        local = prefixWithoutSplittingSurrogatePair(local, MAX_EMAIL_LOCAL_PART);
        int localCodePoints = local.codePointCount(0, local.length());
        local = StringUtils.rightPad(local, local.length() + Math.min(maxLocalCodePoints - localCodePoints, MAX_EMAIL_LOCAL_PART - local.length()), 'a');
        if (local.endsWith(".")) {
            // a local part cannot end with a dot
            local = local.substring(0, local.length() - 1) + "a";
        }
        int domainLength = length - 1 - local.codePointCount(0, local.length());
        if (domainLength > MAX_HOSTNAME) {
            return null;
        }
        return local + "@" + hostnameOfLength(domainLength - 3) + ".co";
    }

    /**
     * @return a hostname of {@code a} labels of at most 63 characters, of exactly {@code length} characters,
     * or {@code null}
     */
    static String hostnameOfLength(int length) {
        if (length < 1 || length > MAX_HOSTNAME) {
            return null;
        }
        StringBuilder hostname = new StringBuilder(length);
        int remaining = length;
        while (remaining > MAX_LABEL) {
            // leave at least one character for the label after the dot
            int label = Math.min(MAX_LABEL, remaining - 2);
            hostname.append("a".repeat(label)).append('.');
            remaining -= label + 1;
        }
        return hostname.append("a".repeat(remaining)).toString();
    }

    /**
     * @return an address such as {@code 100.10.1.1} of exactly {@code length} characters, from 7 to 15, or {@code null}
     */
    static String ipv4OfLength(int length) {
        if (length < 7 || length > 15) {
            return null;
        }
        StringBuilder address = new StringBuilder();
        int extraDigits = length - 7;
        for (int octet = 0; octet < 4; octet++) {
            int digits = 1 + Math.min(2, extraDigits);
            extraDigits -= digits - 1;
            address.append(octet > 0 ? "." : "").append("1").append("0".repeat(digits - 1));
        }
        return address.toString();
    }

    /**
     * @return an address of exactly {@code length} characters, from 2 to 39: {@code ::} followed by groups of
     * {@code 1}s up to 14, such as {@code ::1}, then eight groups of 1 to 4 digits, such as {@code 1:1:1:1:1:1:1:10}
     */
    static String ipv6OfLength(int length) {
        if (length < 2 || length > 39) {
            return null;
        }
        StringBuilder address = new StringBuilder();
        if (length < 15) {
            address.append("::");
            int remaining = length - 2;
            while (remaining > 0) {
                // leave at least one digit for a group after the colon
                int digits = remaining <= 4 ? remaining : Math.min(4, remaining - 2);
                address.append("1".repeat(digits));
                remaining -= digits;
                if (remaining > 0) {
                    address.append(':');
                    remaining--;
                }
            }
            return address.toString();
        }
        int extraDigits = length - 15;
        for (int group = 0; group < 8; group++) {
            int digits = 1 + Math.min(3, extraDigits);
            extraDigits -= digits - 1;
            address.append(group > 0 ? ":" : "").append("1").append("0".repeat(digits - 1));
        }
        return address.toString();
    }

    private static String uriOfLength(String value, int length, int target) {
        if (target > length) {
            return value + "/" + "a".repeat(target - length - 1);
        }
        if (target >= 5) {
            return "urn:" + "a".repeat(target - 4);
        }
        return target >= 3 ? "a:" + "a".repeat(target - 2) : null;
    }

    /**
     * Whether JSON Schema's {@code pattern}, which is not anchored, finds a match in {@code value}, within the
     * reads left in {@code reads} (see {@link BoundedPattern}); a pattern Java cannot compile counts as matching,
     * since its value cannot be judged here.
     *
     * @return {@code null} when the check ran out of reads or stack, so callers keep the value they would
     * otherwise have replaced
     */
    static Boolean matchesPattern(String pattern, String value, BoundedPattern.Reads reads) {
        BoundedPattern.Compiled compiled = BoundedPattern.compile(pattern);
        return compiled == null ? Boolean.TRUE : BoundedPattern.find(compiled, value, reads);
    }

    /**
     * @return whether {@code value} is a valid {@code format}, or {@code null} for a format not checked here;
     * each check is linear in the value, and a value longer than the format allows fails before any parsing
     */
    static Boolean satisfiesFormat(String format, String value) {
        if (format == null || value == null) {
            return null;
        }
        return switch (format) {
            case "date" -> value.length() <= MAX_DATE && parses(() -> LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE));
            case "date-time" -> value.length() <= MAX_DATE_TIME && value.indexOf('T') == 10 && parses(() -> OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            case "email" -> isEmail(value);
            case "uuid" -> value.length() == 36 && UUID_TEXT.matcher(value).matches();
            case "ipv4" -> value.length() <= MAX_IPV4 && IPV4.matcher(value).matches();
            case "ipv6" -> value.length() <= MAX_IPV6 && isIpv6(value);
            case "hostname" -> value.length() <= MAX_HOSTNAME && HOSTNAME.matcher(value).matches();
            case "uri" -> isAbsoluteUri(value);
            default -> null;
        };
    }

    /**
     * Whether {@code value} is {@code local@domain}, at most 320 characters with no whitespace and one
     * {@code @}, a local part of at most 64 characters, and a domain holding a {@code .} that neither starts nor
     * ends it. A scan, not a regex, since a regex with overlapping parts is quadratic on a long value that fails.
     */
    static boolean isEmail(String value) {
        if (value.length() > MAX_EMAIL) {
            return false;
        }
        int at = -1;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == ' ' || character == '\t' || character == '\n' || character == '\013' || character == '\f' || character == '\r') {
                return false;
            }
            if (character == '@') {
                if (at >= 0) {
                    return false;
                }
                at = index;
            }
        }
        int dot = at > 0 && at <= MAX_EMAIL_LOCAL_PART ? value.indexOf('.', at + 2) : -1;
        return dot >= 0 && dot < value.length() - 1;
    }

    private static boolean parses(Runnable parse) {
        try {
            parse.run();
            return true;
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    /**
     * Whether {@code value} is an IPv6 address in RFC 4291 text form: eight groups of 1 to 4 hex digits, at most
     * one {@code ::} standing for one or more zero groups, and optionally a dotted IPv4 address as the last two.
     */
    static boolean isIpv6(String value) {
        int compression = value.indexOf("::");
        if (compression >= 0 && value.indexOf("::", compression + 1) >= 0) {
            return false;
        }
        if (compression < 0) {
            return ipv6Groups(value, true) == 8;
        }
        String head = value.substring(0, compression);
        String tail = value.substring(compression + 2);
        int headGroups = head.isEmpty() ? 0 : ipv6Groups(head, false);
        int tailGroups = tail.isEmpty() ? 0 : ipv6Groups(tail, true);
        return headGroups >= 0 && tailGroups >= 0 && headGroups + tailGroups <= 7;
    }

    /**
     * @return how many 16-bit groups the colon-separated {@code text} holds, a final dotted IPv4 address
     * counting as two when {@code last}, or -1 when it is not valid
     */
    private static int ipv6Groups(String text, boolean last) {
        String[] groups = text.split(":", -1);
        int count = 0;
        for (int index = 0; index < groups.length; index++) {
            String group = groups[index];
            if (last && index == groups.length - 1 && group.indexOf('.') >= 0) {
                if (!IPV4.matcher(group).matches()) {
                    return -1;
                }
                count += 2;
            } else if (HEXTET.matcher(group).matches()) {
                count++;
            } else {
                return -1;
            }
        }
        return count;
    }

    private static boolean isAbsoluteUri(String value) {
        try {
            return new URI(value).isAbsolute();
        } catch (URISyntaxException invalid) {
            return false;
        }
    }

    /**
     * Chooses the value of a schema with both a {@code pattern} and a checked {@code format}: {@code generated},
     * the value made from the pattern, when it is a valid format; else {@code formatValue} when it matches the
     * pattern; else the generated text laid over the start of {@code formatValue}, such as {@code 2030-} over
     * {@code 2018-11-13T20:20:39+00:00}, when that is both; else {@code generated}, since the pattern is the
     * more explicit constraint. A pattern check that runs out of {@code reads} counts as no match.
     */
    static String reconcilePatternAndFormat(String pattern, String format, String generated, String formatValue, BoundedPattern.Reads reads) {
        if (!Boolean.FALSE.equals(satisfiesFormat(format, generated))) {
            return generated;
        }
        if (formatValue != null && !Boolean.FALSE.equals(satisfiesFormat(format, formatValue)) && Boolean.TRUE.equals(matchesPattern(pattern, formatValue, reads))) {
            return formatValue;
        }
        if (formatValue != null && generated.length() < formatValue.length()) {
            String overlaid = generated + formatValue.substring(generated.length());
            if (Boolean.TRUE.equals(satisfiesFormat(format, overlaid)) && Boolean.TRUE.equals(matchesPattern(pattern, overlaid, reads))) {
                return overlaid;
            }
        }
        return generated;
    }

    // --- numbers ---

    /**
     * @return {@code value} when it is a multiple of {@code multipleOf}, else the multiple below it, or the one
     * above when that is below {@code minimum}; {@code value} when no multiple lies within the bounds. For an
     * integer the step is the smallest integer multiple of {@code multipleOf}, so {@code 1.5} gives {@code 3}.
     */
    static BigDecimal multipleOfWithin(BigDecimal value, BigDecimal multipleOf, BigDecimal minimum, BigDecimal maximum, boolean integer) {
        if (value == null || multipleOf == null || multipleOf.signum() <= 0) {
            return value;
        }
        BigDecimal step = integer ? integerStep(multipleOf) : multipleOf.stripTrailingZeros();
        if (value.remainder(step).signum() == 0) {
            return value;
        }
        BigDecimal candidate = value.divide(step, 0, RoundingMode.FLOOR).multiply(step);
        if (minimum != null && candidate.compareTo(minimum) < 0) {
            candidate = candidate.add(step);
        }
        if ((minimum != null && candidate.compareTo(minimum) < 0) || (maximum != null && candidate.compareTo(maximum) > 0)) {
            return value;
        }
        return candidate;
    }

    static BigDecimal integerStep(BigDecimal multipleOf) {
        BigDecimal stripped = multipleOf.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            return stripped;
        }
        BigInteger unscaled = stripped.unscaledValue();
        BigInteger denominator = BigInteger.TEN.pow(stripped.scale());
        return new BigDecimal(unscaled.divide(unscaled.gcd(denominator)));
    }

    // --- objects ---

    /**
     * @return the property names to generate, in declaration order: all of them, or, when the ones the example
     * keeps (see {@link ExampleBuilder#omittedFromExample}) are more than {@code maxProperties}, the required ones and
     * then the first others up to it; the caller still leaves out those it omits
     */
    static Collection<String> propertyNames(Schema<?> schema, Map<String, Schema> properties, ExampleBuilder.Direction direction) {
        Integer maxProperties = schema.getMaxProperties();
        if (maxProperties == null || properties.size() <= maxProperties) {
            return properties.keySet();
        }
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, Schema> entry : properties.entrySet()) {
            if (!ExampleBuilder.omittedFromExample(entry.getValue(), direction)) {
                names.add(entry.getKey());
            }
        }
        if (names.size() <= maxProperties) {
            return names;
        }
        Set<String> required = schema.getRequired() != null ? new HashSet<>(schema.getRequired()) : Set.of();
        Set<String> kept = new HashSet<>();
        for (String name : names) {
            if (required.contains(name)) {
                kept.add(name);
            }
        }
        for (String name : names) {
            if (kept.size() >= maxProperties) {
                break;
            }
            kept.add(name);
        }
        names.removeIf(name -> !kept.contains(name));
        return names;
    }
}
