package org.mockserver.matchers;

import java.util.List;

/**
 * Names the kind of a recorded match difference with a fixed label, for surfaces that must not carry
 * the values a difference holds, such as the data-plane closest-match hint header. The label is always
 * one of the constants below, never text taken from the difference itself.
 */
public final class MismatchKind {

    // prefix of the difference text -> label; a longer prefix is listed before any prefix of it
    private static final String[][] KINDS = {
        {"exception while perform json match failed", "json mismatch"},
        {"json-rpc params schema validation undecided", "schema validation undecided"},
        {"graphql variables schema validation undecided", "schema validation undecided"},
        {"json-rpc params schema validation failed", "json-rpc params schema mismatch"},
        {"graphql variables schema match failed", "graphql variables schema mismatch"},
        {"graphql variables schema validation failed", "graphql variables schema mismatch"},
        {"graphql AST match undecided", "match undecided"},
        {"json path match undecided", "match undecided"},
        {"json match undecided", "match undecided"},
        {"xpath match undecided", "match undecided"},
        {"xml match undecided", "match undecided"},
        {"json schema match failed", "json schema mismatch"},
        {"json schema match undecided", "schema validation undecided"},
        {"xml schema match undecided", "schema validation undecided"},
        {"schema match undecided", "schema validation undecided"},
        {"json-rpc batch match failed", "json-rpc mismatch"},
        {"json-rpc match failed", "json-rpc mismatch"},
        {"json path match failed", "json path mismatch"},
        {"json match failed", "json mismatch"},
        {"graphql AST match failed", "graphql mismatch"},
        {"graphql match failed", "graphql mismatch"},
        {"xml schema match failed", "xml schema mismatch"},
        {"xpath match failed", "xpath mismatch"},
        {"xml match failed", "xml mismatch"},
        {"schema match failed", "schema mismatch"},
        {"validation failed", "schema mismatch"},
        {"string or regex match failed", "string or regex mismatch"},
        {"exact string match failed", "exact string mismatch"},
        {"substring match failed", "substring mismatch"},
        {"fuzzy string match failed", "fuzzy string mismatch"},
        {"numeric comparison match failed", "numeric comparison mismatch"},
        {"date-time match failed", "date-time mismatch"},
        {"boolean match failed", "boolean mismatch"},
        {"binary match failed", "binary mismatch"},
        {"binary body didn't match", "binary mismatch"},
        {"multimap subset match failed", "missing or different entry"},
        {"multimap matching key match failed", "missing or different entry"},
        {"multimap match failed", "missing or different entry"},
        {"map subset match failed", "missing or different entry"},
        {"accept header content-negotiation match failed", "content negotiation mismatch"},
        {"client ip match failed", "client ip mismatch"},
        {"client certificate", "client certificate mismatch"},
        {"jwt", "jwt mismatch"},
        {"dns", "dns mismatch"},
        {"statusCode match failed", "status code mismatch"}
    };

    private MismatchKind() {
    }

    /**
     * The label of the last difference recorded for a field, the one a multi-value matcher records after its
     * per-entry checks, or {@code null} when there is none or its kind is not known.
     */
    public static String of(List<String> differences) {
        if (differences == null || differences.isEmpty()) {
            return null;
        }
        String difference = differences.get(differences.size() - 1);
        if (difference == null) {
            return null;
        }
        String text = difference.stripLeading();
        for (String[] kind : KINDS) {
            if (text.startsWith(kind[0])) {
                return kind[1];
            }
        }
        return null;
    }
}
