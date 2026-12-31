package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.BoundedValidationErrors;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.xmlschema.XmlSchemaValidator;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertEquals;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.matchers.NotMatcher.notMatcher;
import static org.mockserver.model.HttpRequest.request;

/**
 * @author jamesdbloom
 */
public class XmlSchemaMatcherTest {

    private final String XML_SCHEMA = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" + NEW_LINE +
        "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\" elementFormDefault=\"qualified\" attributeFormDefault=\"unqualified\">" + NEW_LINE +
        "    <!-- XML Schema Generated from XML Document on Wed Jun 28 2017 21:52:45 GMT+0100 (BST) -->" + NEW_LINE +
        "    <!-- with XmlGrid.net Free Online Service http://xmlgrid.net -->" + NEW_LINE +
        "    <xs:element name=\"notes\">" + NEW_LINE +
        "        <xs:complexType>" + NEW_LINE +
        "            <xs:sequence>" + NEW_LINE +
        "                <xs:element name=\"note\" maxOccurs=\"unbounded\">" + NEW_LINE +
        "                    <xs:complexType>" + NEW_LINE +
        "                        <xs:sequence>" + NEW_LINE +
        "                            <xs:element name=\"to\" type=\"xs:string\"></xs:element>" + NEW_LINE +
        "                            <xs:element name=\"from\" type=\"xs:string\"></xs:element>" + NEW_LINE +
        "                            <xs:element name=\"heading\" type=\"xs:string\"></xs:element>" + NEW_LINE +
        "                            <xs:element name=\"body\" type=\"xs:string\"></xs:element>" + NEW_LINE +
        "                        </xs:sequence>" + NEW_LINE +
        "                    </xs:complexType>" + NEW_LINE +
        "                </xs:element>" + NEW_LINE +
        "            </xs:sequence>" + NEW_LINE +
        "        </xs:complexType>" + NEW_LINE +
        "    </xs:element>" + NEW_LINE +
        "</xs:schema>";

    private final MockServerLogger mockServerLogger = new MockServerLogger();

    @Test
    public void shouldMatchValidXml() {
        // given
        XmlSchemaMatcher matcher = new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA);
        String validXml = "<notes>" +
            "<note>" +
            "<to>Bob</to>" +
            "<from>Alice</from>" +
            "<heading>Reminder</heading>" +
            "<body>Don't forget the meeting</body>" +
            "</note>" +
            "</notes>";

        // then - valid document matches
        assertThat("valid XML with all required child elements should match schema", matcher.matches(null, validXml), is(true));
    }

    @Test
    public void shouldMatchValidXmlWithMultipleNotes() {
        // given
        XmlSchemaMatcher matcher = new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA);
        String validXml = "<notes>" +
            "<note>" +
            "<to>Bob</to>" +
            "<from>Alice</from>" +
            "<heading>Reminder</heading>" +
            "<body>Meeting at 3pm</body>" +
            "</note>" +
            "<note>" +
            "<to>Charlie</to>" +
            "<from>Dave</from>" +
            "<heading>Update</heading>" +
            "<body>Project status</body>" +
            "</note>" +
            "</notes>";

        // then
        assertThat("valid XML with multiple note elements should match schema", matcher.matches(null, validXml), is(true));
    }

    @Test
    public void shouldNotMatchInvalidXml() {
        // given - missing required child elements
        XmlSchemaMatcher matcher = new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA);
        String invalidXml = "<notes><note><to>Bob</to></note></notes>";

        // when
        assertThat("XML missing required elements (from, heading, body) should not match", matcher.matches(new MatchDifference(false, request()), invalidXml), is(false));
    }

    @Test
    public void shouldNotMatchXmlWithWrongRootElement() {
        // given - root element is not "notes"
        XmlSchemaMatcher matcher = new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA);
        String invalidXml = "<wrong><to>Bob</to></wrong>";

        // when
        assertThat("XML with wrong root element 'wrong' instead of 'notes' should not match", matcher.matches(new MatchDifference(false, request()), invalidXml), is(false));
    }

    @Test
    public void shouldNotMatchEmptyString() {
        // given
        XmlSchemaMatcher matcher = new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA);

        // then - blank string does not match
        assertThat("empty string should not match XML schema", matcher.matches(new MatchDifference(false, request()), ""), is(false));
    }

    @Test
    public void shouldNotMatchNull() {
        // given
        XmlSchemaMatcher matcher = new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA);

        // then - null does not match
        assertThat("null should not match XML schema", matcher.matches(new MatchDifference(false, request()), null), is(false));
    }

    @Test
    public void shouldRecordDifferenceWhenNotMatching() {
        // given
        XmlSchemaMatcher matcher = new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA);
        String invalidXml = "<notes><note><to>Bob</to></note></notes>";
        MatchDifference matchDifference = new MatchDifference(true, request());
        matchDifference.currentField(MatchDifference.Field.BODY);

        // when
        assertThat("invalid XML should not match schema", matcher.matches(matchDifference, invalidXml), is(false));

        // then - a difference was recorded containing schema-related diagnostic
        assertThat("match differences should be recorded for BODY field", matchDifference.getDifferences(MatchDifference.Field.BODY).isEmpty(), is(false));
    }

    @Test
    public void shouldHandleNonXmlInput() {
        // given - completely non-XML input that will cause a parsing exception
        XmlSchemaMatcher matcher = new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA);
        String nonXml = "this is not xml at all";
        MatchDifference matchDifference = new MatchDifference(true, request());
        matchDifference.currentField(MatchDifference.Field.BODY);

        // when - the matcher catches the exception and returns false
        assertThat("non-XML input should not match XML schema", matcher.matches(matchDifference, nonXml), is(false));

        // then - a difference was recorded
        assertThat("match differences should be recorded for non-XML input", matchDifference.getDifferences(MatchDifference.Field.BODY).isEmpty(), is(false));
    }

    private static final String TWO_ERRORS = "<notes><note><to>Bob</to><heading>Hi</heading><body>x</body></note><note><to>Al</to></note></notes>";

    private static MatchDifference body(MatchDifference context) {
        return context.currentField(MatchDifference.Field.BODY);
    }

    /**
     * A validator that counts how often every error is listed, and can be made to fail doing it.
     */
    private XmlSchemaMatcher countingMatcher(AtomicInteger reports, boolean reportFails) {
        return new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA, new XmlSchemaValidator(mockServerLogger, XML_SCHEMA) {
            @Override
            public SchemaProblemReport report(String xml, BooleanSupplier stop) throws Exception {
                reports.incrementAndGet();
                if (reportFails) {
                    throw new IllegalStateException("listing failed");
                }
                return super.report(xml, stop);
            }
        });
    }

    @Test
    public void shouldGiveOnlyTheFirstErrorWhenMatchingARequest() {
        MatchDifference context = body(new MatchDifference(true, request()));

        assertThat(new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA).matches(context, TWO_ERRORS), is(false));

        assertThat(context.getDifferences(MatchDifference.Field.BODY), contains(
            "  xml schema match failed because:" + NEW_LINE + NEW_LINE +
                "    1 error:" + NEW_LINE +
                "     - line 1, column 35, <heading>: unexpected element, expected <from> (cvc-complex-type.2.4.a); checking stops at the first error, so there may be more" + NEW_LINE + NEW_LINE +
                "   schema:" + NEW_LINE + NEW_LINE +
                "    " + XML_SCHEMA.substring(0, 200).replace(NEW_LINE, NEW_LINE + "    ") + "... (" + XML_SCHEMA.length() + " characters)" + NEW_LINE));
        assertThat(context.getSchemaProblems(MatchDifference.Field.BODY), hasSize(1));
        assertThat(context.getSchemaProblems(MatchDifference.Field.BODY).get(0).getSchemaType(), is(SchemaProblem.SchemaType.XML_SCHEMA));
    }

    @Test
    public void shouldListEveryErrorForAnExplanation() {
        MatchDifference context = body(new MatchDifference(true, request()).suppressMatchResultLogging().listEveryError());

        assertThat(new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA).matches(context, TWO_ERRORS), is(false));

        String difference = context.getDifferences(MatchDifference.Field.BODY).get(0);
        assertThat(difference, containsString("    2 errors:" + NEW_LINE +
            "     - line 1, column 35, <heading>: unexpected element, expected <from> (cvc-complex-type.2.4.a)" + NEW_LINE +
            "     - line 1, column 92, <note>: is missing a child element, expected <from> (cvc-complex-type.2.4.b)" + NEW_LINE));
        assertThat("the body is not repeated", difference, not(containsString("Bob")));
        assertThat(context.getSchemaProblems(MatchDifference.Field.BODY), hasSize(2));
    }

    @Test
    public void shouldListEveryErrorOnlyForAnExplanationOfADocumentThatDoesNotMatch() {
        AtomicInteger reports = new AtomicInteger();
        String validXml = "<notes><note><to>Bob</to><from>Alice</from><heading>Hi</heading><body>x</body></note></notes>";
        BoundedValidationErrors.Budget usedUp = new BoundedValidationErrors.Budget();
        usedUp.keeps(Integer.MAX_VALUE);

        assertThat(countingMatcher(reports, false).matches(null, TWO_ERRORS), is(false));
        assertThat(countingMatcher(reports, false).matches(new MatchDifference(false, request()), TWO_ERRORS), is(false));
        assertThat(countingMatcher(reports, false).matches(body(new MatchDifference(true, request())), TWO_ERRORS), is(false));
        // as the closest-match hint header and the closest-match field count evaluate
        assertThat(countingMatcher(reports, false).matches(body(new MatchDifference(true, request()).suppressMatchResultLogging()), TWO_ERRORS), is(false));
        assertThat(countingMatcher(reports, false).matches(body(new MatchDifference(false, request()).suppressMatchResultLogging().listEveryError()), TWO_ERRORS), is(false));
        assertThat(countingMatcher(reports, false).matches(body(new MatchDifference(true, request()).suppressMatchResultLogging().listEveryError()), validXml), is(true));
        assertThat(countingMatcher(reports, false).matches(body(new MatchDifference(true, request()).suppressMatchResultLogging().listEveryError()), "<notes><note>"), is(false));
        assertThat(countingMatcher(reports, false).matches(body(new ValidationReportLimitedMatchDifference(true, request(), usedUp).suppressMatchResultLogging().listEveryError()), TWO_ERRORS), is(false));
        assertThat(reports.get(), is(0));

        assertThat(countingMatcher(reports, false).matches(body(new MatchDifference(true, request()).suppressMatchResultLogging().listEveryError()), TWO_ERRORS), is(false));
        assertThat(reports.get(), is(1));
        assertThat(countingMatcher(reports, false).matches(body(new MatchDifference(true, request()).listEveryError().nestedContext(true, request())), TWO_ERRORS), is(false));
        assertThat("a nested context lists as its parent does", reports.get(), is(2));
    }

    @Test
    public void shouldTellTheListingWhenItsTimeoutHasPassed() throws Exception {
        MockServerLogger timingOut = new MockServerLogger(configuration().regexMatchingTimeoutMillis(200L), XmlSchemaMatcherTest.class);
        AtomicReference<BooleanSupplier> stopGiven = new AtomicReference<>();
        AtomicBoolean stopAtFirst = new AtomicBoolean(true);
        XmlSchemaMatcher matcher = new XmlSchemaMatcher(timingOut, XML_SCHEMA, new XmlSchemaValidator(timingOut, XML_SCHEMA) {
            @Override
            public SchemaProblemReport report(String xml, BooleanSupplier stop) throws Exception {
                stopGiven.set(stop);
                stopAtFirst.set(stop.getAsBoolean());
                return super.report(xml, stop);
            }
        });

        assertThat(matcher.matches(body(new MatchDifference(true, request()).suppressMatchResultLogging().listEveryError()), TWO_ERRORS), is(false));

        assertThat("not stopped within the timeout", stopAtFirst.get(), is(false));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!stopGiven.get().getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat("stopped once the timeout has passed, even without an interrupt", stopGiven.get().getAsBoolean(), is(true));
    }

    @Test
    public void shouldGiveOnlyTheFirstErrorToTheClosestMatchHint() {
        MatchDifference context = body(new MatchDifference(true, request()).suppressMatchResultLogging());

        assertThat(new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA).matches(context, TWO_ERRORS), is(false));

        assertThat(context.getDifferences(MatchDifference.Field.BODY).get(0), containsString("    1 error:" + NEW_LINE +
            "     - line 1, column 35, <heading>: unexpected element, expected <from> (cvc-complex-type.2.4.a); checking stops at the first error, so there may be more" + NEW_LINE));
    }

    @Test
    public void shouldShowTheFirstErrorWhenListingEveryErrorFails() {
        MatchDifference context = body(new MatchDifference(true, request()).suppressMatchResultLogging().listEveryError());
        long mark = MatchIndeterminacy.mark();

        assertThat(countingMatcher(new AtomicInteger(), true).matches(context, TWO_ERRORS), is(false));
        assertThat(notMatcher(countingMatcher(new AtomicInteger(), true)).matches(body(new MatchDifference(true, request()).suppressMatchResultLogging().listEveryError()), TWO_ERRORS), is(true));

        assertThat("listing errors decides nothing", MatchIndeterminacy.since(mark), is(false));
        assertThat(context.getDifferences(MatchDifference.Field.BODY).get(0), containsString("    1 error:" + NEW_LINE +
            "     - line 1, column 35, <heading>: unexpected element, expected <from> (cvc-complex-type.2.4.a); only the first error is shown, because listing every error did not finish" + NEW_LINE));
    }

    @Test
    public void shouldSayTheBodyIsEmpty() {
        MatchDifference context = body(new MatchDifference(true, request()));

        assertThat(new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA).matches(context, ""), is(false));

        assertThat(context.getDifferences(MatchDifference.Field.BODY).get(0), containsString("xml schema match failed because:" + NEW_LINE + NEW_LINE + "    1 error:" + NEW_LINE + "     - the body is empty" + NEW_LINE));
        assertThat(context.getSchemaProblems(MatchDifference.Field.BODY).get(0).getKind(), is(SchemaProblem.Kind.NOT_XML));
    }

    @Test
    public void showHaveCorrectEqualsBehaviour() {
        MockServerLogger mockServerLogger = new MockServerLogger();
        assertEquals(new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA), new XmlSchemaMatcher(mockServerLogger, XML_SCHEMA));
    }
}
