package org.mockserver.validator.xmlschema;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.SchemaProblemReport;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.fail;
import static org.mockserver.character.Character.NEW_LINE;

/**
 * Listing every error of a document stays cheap and stops when asked: it stops at
 * {@link XmlSchemaProblems#MAX_ERRORS_COUNTED} errors, because Xerces's own work for each error grows with the
 * depth it is at, and it stops at the next error or block of the document read once its caller stops waiting.
 */
public class XmlSchemaListingBoundsTest {

    private static final String NESTED = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><xs:element name=\"n\"><xs:complexType><xs:sequence>"
        + "<xs:element ref=\"n\" minOccurs=\"0\" maxOccurs=\"unbounded\"/></xs:sequence>"
        + "<xs:attribute name=\"v\" type=\"xs:int\"/></xs:complexType></xs:element></xs:schema>";
    private static final XmlSchemaValidator NESTED_VALIDATOR = new XmlSchemaValidator(new MockServerLogger(), NESTED);
    private static final String STOPPED = "; checking stopped after 125 errors, so there may be more";

    private static String nested(int depth, String attributes) {
        return ("<n" + attributes + ">").repeat(depth) + "</n>".repeat(depth);
    }

    private static String flat(int elements, String attributes) {
        return "<n>" + ("\n<n" + attributes + "/>").repeat(elements) + "</n>";
    }

    @Test
    public void shouldListADeeplyNestedDocumentWithAnErrorAtEveryLevelQuickly() throws Exception {
        // finding every error of this document takes Xerces time that grows with the square of its depth: minutes
        String xml = nested(60_000, " v=\"q\"");
        NESTED_VALIDATOR.report(nested(200, " v=\"q\""));

        long start = System.nanoTime();
        SchemaProblemReport report = NESTED_VALIDATOR.report(xml);
        long millis = (System.nanoTime() - start) / 1_000_000;

        assertThat(millis, lessThan(2_000L));
        assertThat(report.isStoppedEarly(), is(true));
        assertThat(report.getErrorCount(), is((long) XmlSchemaProblems.MAX_ERRORS_COUNTED));
        assertThat(report.text(), startsWith("125 errors:" + NEW_LINE + " - line 1, column 10, attribute v of <n>: expected a value of type integer, found \"q\" (cvc-datatype-valid.1.2.1)"));
        assertThat(report.text(), endsWith(NEW_LINE + " - 100 more errors not shown" + STOPPED));
        assertThat("the verdict is unchanged", NESTED_VALIDATOR.firstError(xml).isValid(), is(false));
    }

    @Test
    public void shouldSayWhenItStoppedCountingErrors() throws Exception {
        SchemaProblemReport stopped = NESTED_VALIDATOR.report(flat(300, " v=\"q\""));
        SchemaProblemReport counted = NESTED_VALIDATOR.report(flat(XmlSchemaProblems.MAX_ERRORS_COUNTED - 1, " v=\"q\""));

        assertThat(stopped.text().split(NEW_LINE).length, is(1 + 25 + 1));
        assertThat(stopped.text(), startsWith("125 errors:" + NEW_LINE + " - line 2, column "));
        assertThat(stopped.text(), endsWith(NEW_LINE + " - 100 more errors not shown" + STOPPED));
        assertThat(counted.isStoppedEarly(), is(false));
        assertThat(counted.text(), endsWith(NEW_LINE + " - 99 more errors not shown"));
    }

    @Test
    public void shouldStopAtTheNextErrorOnceTheCallerStopsWaiting() throws Exception {
        // small enough to be read in one block, so only an error can notice
        String xml = flat(40, " v=\"q\"");
        AtomicInteger asked = new AtomicInteger();

        try {
            NESTED_VALIDATOR.report(xml, () -> asked.incrementAndGet() > 10);
            fail("expected the listing to stop");
        } catch (CancellationException expected) {
            assertThat(asked.get(), is(11));
        }
        assertThat("a listing nobody stops lists them", NESTED_VALIDATOR.report(xml, () -> false).getErrorCount(), is(40L));
    }

    @Test
    public void shouldStopAtTheNextBlockReadOnceTheCallerStopsWaiting() throws Exception {
        // valid, so no error can notice
        String xml = flat(200_000, " v=\"1\"");
        AtomicInteger asked = new AtomicInteger();

        try {
            NESTED_VALIDATOR.report(xml, () -> asked.incrementAndGet() > 1);
            fail("expected the listing to stop");
        } catch (CancellationException expected) {
            assertThat(asked.get(), lessThanOrEqualTo(2));
        }
        assertThat(NESTED_VALIDATOR.report(xml, () -> false).isValid(), is(true));
    }

    @Test
    public void shouldStopWhenItsThreadIsInterrupted() throws Exception {
        Thread.currentThread().interrupt();
        try {
            NESTED_VALIDATOR.report(flat(10, " v=\"q\""));
            fail("expected the listing to stop");
        } catch (CancellationException expected) {
            assertThat(Thread.interrupted(), is(true));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void shouldStopAfterAFixedNumberOfErrorsEvenWhenEachRepeatsTheLast() throws Exception {
        XmlSchemaProblems.Collector errors = XmlSchemaProblems.documentErrors(() -> false);
        SAXParseException repeated = new SAXParseException("cvc-datatype-valid.1.2.1: 'x' is not a valid value for 'integer'.", null, null, 1, 7);

        for (int i = 1; i < XmlSchemaProblems.MAX_ERRORS_READ; i++) {
            errors.error(repeated);
        }
        try {
            errors.error(repeated);
            fail("expected the listing to stop");
        } catch (SAXException expected) {
            assertThat(errors.report().text(), is("1 error:" + NEW_LINE
                + " - line 1, column 7: expected a value of type integer, found \"x\" (cvc-datatype-valid.1.2.1)" + NEW_LINE
                + " - checking stopped after 1 error, so there may be more"));
        }
    }

    @Test
    public void shouldCountAProblemNotShownOnceHoweverOftenItRepeats() throws Exception {
        XmlSchemaProblems.Collector errors = XmlSchemaProblems.documentErrors(() -> false);
        for (int column = 1; column <= 26; column++) {
            errors.error(new SAXParseException("cvc-datatype-valid.1.2.1: 'x' is not a valid value for 'integer'.", null, null, 1, column));
        }
        for (int i = 0; i < 10; i++) {
            errors.error(new SAXParseException("cvc-datatype-valid.1.2.1: 'x' is not a valid value for 'integer'.", null, null, 1, 26));
        }

        assertThat(errors.report().text(), startsWith("26 errors:" + NEW_LINE));
        assertThat(errors.report().text(), endsWith(NEW_LINE + " - 1 more error not shown"));
    }

    @Test
    public void shouldRethrowWhatStoppedTheListingBeforeItFoundAnyError() throws Exception {
        IllegalStateException failure = new IllegalStateException("failed before any error");

        try {
            NESTED_VALIDATOR.report(flat(10, " v=\"q\""), () -> {
                throw failure;
            });
            fail("expected the failure to be rethrown");
        } catch (IllegalStateException thrown) {
            assertThat(thrown, is(failure));
        }
    }
}
