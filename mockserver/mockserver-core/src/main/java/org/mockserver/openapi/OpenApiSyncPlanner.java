package org.mockserver.openapi;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.mockserver.formatting.StringFormatter.prefixWithoutSplittingSurrogatePair;

/**
 * Pure-function helper for incremental OpenAPI sync: given the set of existing
 * expectation ids, the set of newly-generated ids, and the namespace prefixes
 * that the new generation covers, determines which existing ids should be pruned.
 *
 * <p>An existing id is pruned iff it starts with one of the namespace prefixes
 * AND is not in the new id set. This ensures that re-importing a spec updates
 * expectations in place and removes operations no longer present, without
 * affecting expectations from other specs or manually created expectations.
 */
public final class OpenApiSyncPlanner {

    /** Prefix used for all OpenAPI-generated expectation ids. */
    public static final String OPENAPI_ID_PREFIX = "openapi:";

    /**
     * Starts the namespace token of a caller-supplied spec key ({@code openapi:key=<specKey>:}). A derived key holds
     * only {@code [a-z0-9_]}, so it can never contain {@code '='}: the two key spaces cannot collide or prune each other.
     */
    public static final String CALLER_SPEC_KEY_MARKER = "key=";

    /** The longest caller-supplied spec key accepted. */
    public static final int MAX_CALLER_SPEC_KEY_LENGTH = 64;

    /** The rule a caller-supplied spec key must follow, for error messages. */
    public static final String CALLER_SPEC_KEY_RULE = "a specKey must be 1 to " + MAX_CALLER_SPEC_KEY_LENGTH
        + " characters, each a letter, digit, '.', '_' or '-', starting with a letter or digit";

    private static final Pattern CALLER_SPEC_KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0," + (MAX_CALLER_SPEC_KEY_LENGTH - 1) + "}");

    private OpenApiSyncPlanner() {
        // utility class
    }

    /**
     * Computes the set of existing expectation ids that should be removed
     * (pruned) during an incremental OpenAPI sync.
     *
     * @param existingIds        all currently active expectation ids
     * @param newIds             ids generated from the newly-imported spec(s)
     * @param namespacePrefixes  the {@code "openapi:<specKey>:"} prefixes
     *                           covered by this import batch
     * @return the ids to remove — a subset of {@code existingIds}
     */
    public static Set<String> idsToPrune(
        Collection<String> existingIds,
        Collection<String> newIds,
        Collection<String> namespacePrefixes
    ) {
        if (existingIds == null || existingIds.isEmpty()
            || namespacePrefixes == null || namespacePrefixes.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> newIdSet = (newIds instanceof Set)
            ? (Set<String>) newIds
            : new HashSet<>(newIds != null ? newIds : Collections.emptySet());
        return existingIds.stream()
            .filter(id -> id != null
                && namespacePrefixes.stream().anyMatch(id::startsWith)
                && !newIdSet.contains(id))
            .collect(Collectors.toSet());
    }

    /**
     * Derives a stable, collision-resistant spec key for the OpenAPI namespace.
     *
     * <p>The key is {@code <sanitizedTitle>_<shortHash>} (or just {@code <shortHash>}
     * when the title is blank), where the hash is taken over the spec <em>source
     * identity</em> rather than the human title alone. This is the critical
     * correctness property: two <em>different</em> specs that happen to share the
     * same {@code info.title} must never collide into the same namespace, otherwise
     * importing one would prune/overwrite the other's expectations (cross-spec
     * data loss).
     *
     * <p><b>Identity semantics by source kind</b>
     * <ul>
     *   <li><b>URL / file reference</b> ({@link OpenAPIParser#isSpecUrl} is true):
     *       the source <em>reference string</em> is the stable identity. Re-importing
     *       the same URL yields the same key (so incremental sync keeps pruning
     *       removed operations) while a different URL yields a different key.</li>
     *   <li><b>Inline payload</b>: the payload <em>content</em> is the identity.
     *       Re-importing the byte-identical payload yields the same key (incremental
     *       sync still works for the unchanged-payload case); editing the payload
     *       changes the key, so the previous version's stale operations are NOT
     *       pruned on edit — they simply become orphaned under the old namespace.
     *       This trade-off is deliberate: collision-resistance (no cross-spec
     *       deletion) outranks pruning-on-inline-edit. Callers that need clean
     *       incremental sync of an evolving spec should reference it by URL/file, or
     *       give a caller-supplied key (see {@link #namespaceToken(String, String, String)}).</li>
     * </ul>
     *
     * @param title            the parsed {@code openAPI.getInfo().getTitle()}, may be null/blank
     * @param specUrlOrPayload the raw spec URL/file reference or inline payload (the source identity)
     * @return a non-null, collision-resistant spec key safe for use as a namespace token
     */
    public static String deriveSpecKey(String title, String specUrlOrPayload) {
        String sanitizedTitle = specKeyFromTitle(title);
        String hash = specKeyFromHash(specUrlOrPayload);
        return sanitizedTitle == null ? hash : sanitizedTitle + "_" + hash;
    }

    /**
     * Derives the human-readable portion of a spec key from an OpenAPI title. The
     * title is lowercased and every non-alphanumeric character is replaced with
     * {@code '_'}.
     *
     * <p>NOTE: a title alone is NOT a safe namespace — distinct specs can share a
     * title. Use {@link #deriveSpecKey(String, String)} for the full collision-resistant key.
     *
     * @param title the parsed {@code openAPI.getInfo().getTitle()}, may be null/blank
     * @return sanitized key, or {@code null} if the title is blank
     */
    public static String specKeyFromTitle(String title) {
        if (title == null || title.isBlank()) {
            return null;
        }
        return title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "_");
    }

    /**
     * Derives a stable spec key by hashing the spec payload/URL source identity.
     * Returns a short 16-character hex hash suitable for use as a namespace token.
     *
     * <p>The same input always yields the same hash (so re-importing the same
     * source re-targets the same namespace); different inputs yield different
     * hashes with high probability (so distinct sources get distinct namespaces).
     *
     * @param specUrlOrPayload the raw spec URL or inline payload
     * @return a 16-character lowercase hex string
     */
    public static String specKeyFromHash(String specUrlOrPayload) {
        if (specUrlOrPayload == null) {
            return "0000000000000000";
        }
        // SHA-256 (truncated) rather than String.hashCode(): a 32-bit hash is too
        // collision-prone for a token that guards against cross-spec deletion.
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(specUrlOrPayload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the JLS to be present on every JVM; fall back defensively.
            return String.format("%016x", (long) specUrlOrPayload.hashCode());
        }
    }

    /**
     * Checks a caller-supplied spec key: 1 to {@value #MAX_CALLER_SPEC_KEY_LENGTH} characters, each a letter, digit,
     * {@code '.'}, {@code '_'} or {@code '-'}, the first a letter or digit. Case matters.
     *
     * @param specKey the key the caller gave, or {@code null} when none was given
     * @return {@code specKey}, unchanged
     * @throws IllegalArgumentException when a key was given and breaks those rules
     */
    public static String validateCallerSpecKey(String specKey) {
        if (specKey != null && !CALLER_SPEC_KEY.matcher(specKey).matches()) {
            throw new IllegalArgumentException(invalidCallerSpecKeyMessage(specKey));
        }
        return specKey;
    }

    /**
     * The message for a caller-supplied spec key that breaks the rules of {@link #validateCallerSpecKey(String)}.
     */
    public static String invalidCallerSpecKeyMessage(String specKey) {
        String shown = specKey.length() > MAX_CALLER_SPEC_KEY_LENGTH + 16 ? prefixWithoutSplittingSurrogatePair(specKey, MAX_CALLER_SPEC_KEY_LENGTH + 16) + "..." : specKey;
        shown = shown.replaceAll("\\p{Cntrl}", "?");
        return "invalid specKey \"" + shown + "\", " + CALLER_SPEC_KEY_RULE;
    }

    /**
     * The message for a request in which two specs share a caller-supplied spec key, as the second would prune the first.
     */
    public static String duplicateCallerSpecKeyMessage(String specKey) {
        return "\"specKey\" \"" + specKey + "\" is given to more than one spec in the request, give each spec its own \"specKey\"";
    }

    /**
     * The namespace token of an import: {@code key=<specKey>} when the caller gave a key, otherwise the key derived by
     * {@link #deriveSpecKey(String, String)}, unchanged.
     *
     * @param callerSpecKey    the key the caller gave, or {@code null}
     * @param title            the parsed {@code openAPI.getInfo().getTitle()}, may be null/blank
     * @param specUrlOrPayload the raw spec URL/file reference or inline payload
     * @throws IllegalArgumentException when {@code callerSpecKey} is invalid
     */
    public static String namespaceToken(String callerSpecKey, String title, String specUrlOrPayload) {
        if (callerSpecKey != null) {
            return CALLER_SPEC_KEY_MARKER + validateCallerSpecKey(callerSpecKey);
        }
        return deriveSpecKey(title, specUrlOrPayload);
    }

    /**
     * The namespace prefix of a caller-supplied spec key, i.e. {@code "openapi:key=<specKey>:"}.
     *
     * @throws IllegalArgumentException when {@code callerSpecKey} is invalid
     */
    public static String callerNamespacePrefix(String callerSpecKey) {
        return namespacePrefix(CALLER_SPEC_KEY_MARKER + validateCallerSpecKey(Objects.requireNonNull(callerSpecKey, "callerSpecKey")));
    }

    /**
     * Builds the namespace prefix for a given spec key, i.e.
     * {@code "openapi:<specKey>:"}.
     *
     * @param specKey the sanitized spec key (from title or hash)
     * @return the namespace prefix string
     */
    public static String namespacePrefix(String specKey) {
        return OPENAPI_ID_PREFIX + specKey + ":";
    }
}
