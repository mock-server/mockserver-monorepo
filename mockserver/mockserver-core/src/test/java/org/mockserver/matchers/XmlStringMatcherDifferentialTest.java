package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.xmlunit.builder.DiffBuilder;
import org.xmlunit.builder.Input;
import org.xmlunit.diff.DefaultNodeMatcher;
import org.xmlunit.diff.Diff;
import org.xmlunit.diff.Difference;
import org.xmlunit.diff.DifferenceEvaluators;
import org.xmlunit.diff.ElementSelectors;
import org.xmlunit.placeholder.PlaceholderDifferenceEvaluator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;

/**
 * XmlStringMatcher strips whitespace and comments itself, with a stylesheet compiled once, instead of
 * through DiffBuilder's ignoreWhitespace(), normalizeWhitespace() and ignoreComments(). Every pair of
 * documents below must give the same differences, or the same failure, through both pipelines.
 */
public class XmlStringMatcherDifferentialTest {

    private static final List<String> CORPUS = Arrays.asList(
        "<a>x</a>",
        "<a> x </a>",
        "<a>x<!-- c -->y</a>",
        "<a>xy</a>",
        "<a>x <!-- c --> y</a>",
        "<a>x y</a>",
        "<a>x  y</a>",
        "<a>\t x \n<!--\nmulti\nline\n-->\n y \t</a>",
        "<a> <!-- c --> </a>",
        "<a/>",
        "<a><!-- c --></a>",
        "<a><!----></a>",
        "<a>-- not a comment --</a>",
        "<!-- lead --><a>x</a><!-- trail -->",
        "<a><b>1</b><!-- c --><b>2</b></a>",
        "<a><b>1</b><b>2</b></a>",
        "<a>\n  <b>1</b>\n  <b>2</b>\n</a>",
        "<a><b>2</b><b>1</b></a>",
        "<a><b>1<!--c--></b>  <!--c2-->  <c/></a>",
        "<a><![CDATA[x]]><!-- c -->y</a>",
        "<a><![CDATA[ x ]]></a>",
        "<a>x<?pi data?>y</a>",
        "<a>x<?pi data?></a>",
        "<?xml-stylesheet type=\"text/xsl\" href=\"http://192.0.2.1/s.xsl\"?><a>x</a>",
        "<p:a xmlns:p=\"urn:p\">x</p:a>",
        "<q:a xmlns:q=\"urn:p\">x<!--c--></q:a>",
        "<a xmlns=\"urn:p\">x</a>",
        "<a attr=\"1\" b=\"2\">x</a>",
        "<a b=\"2\" attr=\"1\"><!--c-->x</a>",
        "<a>&amp;&lt;<!--c-->&gt;</a>",
        "<a>&amp;&lt;&gt;</a>",
        "<a>café 日本<!-- ü --> 😀</a>",
        "<a>café 日本 😀</a>",
        "<a>${xmlunit.ignore}</a>",
        "<a>${xmlunit.isNumber}</a>",
        "<a>12<!--c-->3</a>",
        "<a>123</a>",
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><a>x</a>",
        "<!DOCTYPE a [<!ENTITY e \"x\">]><a>&e;</a>",
        "<a>x</a",
        "not xml",
        "",
        nested(40, "<!-- level -->x"),
        nested(40, "x"),
        nested(XmlStringMatcher.MAX_ELEMENT_DEPTH + 1, "x")
    );

    private static String nested(int depth, String innermost) {
        StringBuilder xml = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            xml.append("<n>");
        }
        xml.append(innermost);
        for (int i = 0; i < depth; i++) {
            xml.append("</n>");
        }
        return xml.toString();
    }

    private static Diff xmlUnitPipelineDiff(String control, String test) {
        return DiffBuilder.compare(Input.fromString(control))
            .withDocumentBuilderFactory(XmlStringMatcher.DOCUMENT_BUILDER_FACTORY)
            .ignoreComments()
            .ignoreWhitespace()
            .normalizeWhitespace()
            .checkForSimilar()
            .withNodeMatcher(new DefaultNodeMatcher(ElementSelectors.byName))
            .withDifferenceEvaluator(DifferenceEvaluators.chain(new PlaceholderDifferenceEvaluator(), DifferenceEvaluators.Default))
            .withTest(Input.fromString(test))
            .build();
    }

    private static String outcome(Supplier<Diff> diff) {
        try {
            Diff result = diff.get();
            StringBuilder outcome = new StringBuilder("hasDifferences=").append(result.hasDifferences()).append(" toString=").append(result);
            for (Difference difference : result.getDifferences()) {
                outcome.append("\n  ").append(difference);
            }
            return outcome.toString();
        } catch (NullPointerException implicit) {
            // once C2 compiles the throwing site, a JVM-raised NPE is a preallocated one with no message
            // (OmitStackTraceInFastThrow), so its message depends on JIT timing, not on the pipeline
            return "threw " + implicit.getClass().getName();
        } catch (Throwable throwable) {
            return "threw " + throwable.getClass().getName() + ": " + throwable.getMessage();
        }
    }

    @Test
    public void shouldGiveTheSameDifferencesAsXmlUnitsOwnPipeline() {
        assertThat(XmlStringMatcher.DOCUMENT_BUILDER_FACTORY != null, is(true));
        MockServerLogger logger = new MockServerLogger(XmlStringMatcherDifferentialTest.class);
        List<String> mismatches = new ArrayList<>();
        int matchingPairs = 0;
        int comparedPairs = 0;
        for (String control : CORPUS) {
            XmlStringMatcher matcher = new XmlStringMatcher(logger, control);
            List<String> tests = new ArrayList<>(CORPUS);
            tests.add(null);
            for (String test : tests) {
                String expected = outcome(() -> xmlUnitPipelineDiff(control, test));
                String actual = outcome(() -> matcher.diff(test));
                comparedPairs++;
                if (expected.startsWith("hasDifferences=false")) {
                    matchingPairs++;
                }
                if (!expected.equals(actual)) {
                    mismatches.add("control: " + control + "\ntest: " + test + "\nexpected: " + expected + "\nactual: " + actual);
                }
            }
        }
        assertThat(String.join("\n\n", mismatches), mismatches, is(empty()));
        assertThat(comparedPairs, is(CORPUS.size() * (CORPUS.size() + 1)));
        // a corpus where nothing matches, or everything does, could not tell the pipelines apart
        assertThat(matchingPairs, greaterThan(CORPUS.size()));
        assertThat(matchingPairs, lessThan(comparedPairs / 2));
    }
}
