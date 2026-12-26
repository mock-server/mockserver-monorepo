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

/**
 * Bounds the nodes RgxGen visits to generate one string for a pattern, over the same parsed tree it generates
 * from, so the bound cannot read the pattern differently. Unlike the length bound, a repeat of something empty
 * still costs its repetitions: <code>(?:(?:(?:){1000}){1000}){1000}</code> visits a billion nodes for an empty
 * string.
 */
final class RegexGenerationWork implements NodeVisitor {

    private static final int INFINITE_REPETITION = RgxGenOption.INFINITE_PATTERN_REPETITION.getFromPropertiesOrDefault(null);

    private long result;

    private RegexGenerationWork() {
    }

    static long of(RgxGen rgxGen) {
        RegexGenerationWork work = new RegexGenerationWork();
        rgxGen.visit(work);
        return work.result;
    }

    private long workOf(Node node) {
        node.visit(this);
        return result;
    }

    @Override
    public void visit(SymbolSet node) {
        result = 1;
    }

    @Override
    public void visit(Choice node) {
        long most = 0;
        for (Node alternative : node.getNodes()) {
            most = Math.max(most, workOf(alternative));
        }
        result = add(most, 1);
    }

    @Override
    public void visit(FinalSymbol node) {
        result = 1;
    }

    @Override
    public void visit(Repeat node) {
        long repetitions = Math.max(node.getMin(), node.getMax() == -1 ? INFINITE_REPETITION : node.getMax());
        result = add(multiply(Math.max(1, repetitions), workOf(node.getNode())), 1);
    }

    @Override
    public void visit(Sequence node) {
        long total = 1;
        for (Node element : node.getNodes()) {
            total = add(total, workOf(element));
        }
        result = total;
    }

    @Override
    public void visit(NotSymbol node) {
        result = add(workOf(node.getNode()), 1);
    }

    @Override
    public void visit(GroupRef node) {
        result = 1;
    }

    @Override
    public void visit(Group node) {
        result = add(workOf(node.getNode()), 1);
    }

    private static long add(long left, long right) {
        return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    private static long multiply(long left, long right) {
        return left != 0 && right > Long.MAX_VALUE / left ? Long.MAX_VALUE : left * right;
    }
}
