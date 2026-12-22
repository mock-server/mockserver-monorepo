package org.mockserver.openapi.examples;

import net.datafaker.shaded.curiousoddman.rgxgen.RgxGen;
import net.datafaker.shaded.curiousoddman.rgxgen.config.RgxGenOption;
import net.datafaker.shaded.curiousoddman.rgxgen.nodes.Choice;
import net.datafaker.shaded.curiousoddman.rgxgen.nodes.FinalSymbol;
import net.datafaker.shaded.curiousoddman.rgxgen.nodes.Group;
import net.datafaker.shaded.curiousoddman.rgxgen.nodes.GroupRef;
import net.datafaker.shaded.curiousoddman.rgxgen.nodes.Node;
import net.datafaker.shaded.curiousoddman.rgxgen.nodes.NotSymbol;
import net.datafaker.shaded.curiousoddman.rgxgen.nodes.Repeat;
import net.datafaker.shaded.curiousoddman.rgxgen.nodes.Sequence;
import net.datafaker.shaded.curiousoddman.rgxgen.nodes.SymbolSet;
import net.datafaker.shaded.curiousoddman.rgxgen.visitors.NodeVisitor;

import java.util.HashMap;
import java.util.Map;

/**
 * Computes, in one pass over RgxGen's parsed node tree, an upper bound on the length of any string
 * RgxGen can generate for a pattern, so an oversized pattern is rejected before generation. RgxGen is
 * the regex generator Datafaker's {@code regexify} uses (shaded into the Datafaker jar).
 *
 * <p>Unbounded {@code *}, {@code +} and <code>{n,}</code> repeat at most RgxGen's
 * {@code INFINITE_PATTERN_REPETITION} times (or {@code n} when larger). A back-reference to a group
 * that is not complete where it appears (a self or forward reference, whose value can grow with each
 * repetition) is reported as {@link #UNBOUNDED}.</p>
 */
final class RegexLengthBound implements NodeVisitor {

    static final long UNBOUNDED = Long.MAX_VALUE;

    private static final int INFINITE_REPETITION = RgxGenOption.INFINITE_PATTERN_REPETITION.getFromPropertiesOrDefault(null);

    private final Map<Integer, Long> completedGroups = new HashMap<>();
    // inside a negative lookaround RgxGen generates a NON-matching string, which turns an empty literal into one character
    private boolean negated;
    private long result;

    private RegexLengthBound() {
    }

    static long maxLength(RgxGen rgxGen) {
        RegexLengthBound bound = new RegexLengthBound();
        rgxGen.visit(bound);
        return bound.result;
    }

    private long boundOf(Node node) {
        node.visit(this);
        return result;
    }

    @Override
    public void visit(SymbolSet node) {
        result = 1;
    }

    @Override
    public void visit(Choice node) {
        long longest = 0;
        for (Node alternative : node.getNodes()) {
            longest = Math.max(longest, boundOf(alternative));
        }
        result = longest;
    }

    @Override
    public void visit(FinalSymbol node) {
        int length = node.getValue().length();
        result = negated ? Math.max(length, 1) : length;
    }

    @Override
    public void visit(Repeat node) {
        long repetitions = Math.max(node.getMin(), node.getMax() == -1 ? INFINITE_REPETITION : node.getMax());
        result = multiply(repetitions, boundOf(node.getNode()));
    }

    @Override
    public void visit(Sequence node) {
        long total = 0;
        for (Node element : node.getNodes()) {
            total = add(total, boundOf(element));
        }
        result = total;
    }

    @Override
    public void visit(NotSymbol node) {
        boolean wasNegated = negated;
        negated = true;
        try {
            result = boundOf(node.getNode());
        } finally {
            negated = wasNegated;
        }
    }

    @Override
    public void visit(GroupRef node) {
        Long groupBound = completedGroups.get(node.getIndex());
        result = groupBound == null ? UNBOUNDED : (negated ? add(groupBound, 1) : groupBound);
    }

    @Override
    public void visit(Group node) {
        long groupBound = boundOf(node.getNode());
        completedGroups.put(node.getIndex(), groupBound);
        result = groupBound;
    }

    private static long add(long left, long right) {
        return left > UNBOUNDED - right ? UNBOUNDED : left + right;
    }

    private static long multiply(long left, long right) {
        if (left == 0 || right == 0) {
            return 0;
        }
        return left > UNBOUNDED / right ? UNBOUNDED : left * right;
    }
}
