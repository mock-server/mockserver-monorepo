package org.mockserver.validator.xmlschema;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.fail;
import static org.mockserver.character.Character.NEW_LINE;

/**
 * The wording of each kind of XML Schema error, from the JDK's real validator, so a JDK that words its errors
 * differently shows up here as drift.
 */
public class XmlSchemaProblemWordingTest {

    private static final String XS = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"";
    private static final String ORDER = XS + ">"
        + "<xs:element name=\"order\"><xs:complexType><xs:sequence>"
        + "<xs:element name=\"id\" type=\"xs:int\"/>"
        + "<xs:element name=\"state\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:enumeration value=\"NEW\"/><xs:enumeration value=\"DONE\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"code\" minOccurs=\"0\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:pattern value=\"[A-Z]{3}\"/><xs:maxLength value=\"3\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"n\" minOccurs=\"0\"><xs:simpleType><xs:restriction base=\"xs:int\"><xs:minInclusive value=\"1\"/><xs:maxExclusive value=\"10\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"qty\" type=\"xs:int\"/>"
        + "</xs:sequence><xs:attribute name=\"ver\" type=\"xs:int\" use=\"required\"/></xs:complexType></xs:element></xs:schema>";
    private static final String FACETS = XS + ">"
        + "<xs:element name=\"r\"><xs:complexType><xs:sequence>"
        + "<xs:element name=\"d\" minOccurs=\"0\"><xs:simpleType><xs:restriction base=\"xs:decimal\"><xs:totalDigits value=\"3\"/><xs:fractionDigits value=\"1\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"l\" minOccurs=\"0\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:length value=\"2\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"m\" minOccurs=\"0\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:minLength value=\"2\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"mx\" minOccurs=\"0\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:maxLength value=\"2\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"i\" minOccurs=\"0\" maxOccurs=\"unbounded\"><xs:complexType><xs:attribute name=\"id\" type=\"xs:ID\"/><xs:attribute name=\"ref\" type=\"xs:IDREF\"/></xs:complexType></xs:element>"
        + "<xs:element name=\"b\" minOccurs=\"0\" type=\"xs:boolean\"/>"
        + "<xs:element name=\"empty\" minOccurs=\"0\"><xs:complexType/></xs:element>"
        + "<xs:element name=\"s\" minOccurs=\"0\" maxOccurs=\"unbounded\" type=\"xs:string\"/>"
        + "<xs:element name=\"lst\" minOccurs=\"0\"><xs:simpleType><xs:list itemType=\"xs:int\"/></xs:simpleType></xs:element>"
        + "<xs:element name=\"fixed\" minOccurs=\"0\" type=\"xs:string\" fixed=\"k\"/>"
        + "<xs:element name=\"a\" minOccurs=\"0\" maxOccurs=\"2\" type=\"xs:string\"/>"
        + "<xs:element name=\"many\" minOccurs=\"0\"><xs:simpleType><xs:restriction base=\"xs:string\">" + enumeration(12) + "</xs:restriction></xs:simpleType></xs:element>"
        + "</xs:sequence><xs:attribute name=\"f\" fixed=\"x\"/></xs:complexType>"
        + "<xs:unique name=\"u\"><xs:selector xpath=\"s\"/><xs:field xpath=\".\"/></xs:unique>"
        + "</xs:element></xs:schema>";

    private static String enumeration(int count) {
        StringBuilder values = new StringBuilder();
        for (int i = 0; i < count; i++) {
            values.append("<xs:enumeration value=\"v").append(i).append("\"/>");
        }
        return values.toString();
    }

    private static final XmlSchemaValidator ORDER_VALIDATOR = new XmlSchemaValidator(new MockServerLogger(), ORDER);
    private static final XmlSchemaValidator FACETS_VALIDATOR = new XmlSchemaValidator(new MockServerLogger(), FACETS);

    private static String every(XmlSchemaValidator validator, String xml) throws Exception {
        return validator.report(xml).text();
    }

    private static void assertRows(XmlSchemaValidator validator, String[][] rows) throws Exception {
        StringBuilder expected = new StringBuilder();
        StringBuilder actual = new StringBuilder();
        for (String[] row : rows) {
            expected.append(row[0]).append(" -> ").append(oneError(row[1])).append(NEW_LINE);
            actual.append(row[0]).append(" -> ").append(every(validator, row[0])).append(NEW_LINE);
        }
        assertThat(actual.toString(), is(expected.toString()));
    }

    private static String oneError(String line) {
        return "1 error:" + NEW_LINE + " - " + line;
    }

    @Test
    public void shouldWordEachKindOfErrorAsASentenceWithItsCodeAtTheEnd() throws Exception {
        String[][] rows = {
            {"<order ver=\"1\"><id>abc</id><state>NEW</state><qty>1</qty></order>", "line 1, column 28, <id>: expected a value of type integer, found \"abc\" (cvc-datatype-valid.1.2.1)"},
            {"<order ver=\"1\"><id>1</id><state>NEW</state><foo/><qty>1</qty></order>", "line 1, column 50, <foo>: unexpected element, expected one of <code>, <n>, <qty> (cvc-complex-type.2.4.a)"},
            {"<order ver=\"1\"><id>1</id><state>NEW</state></order>", "line 1, column 52, <order>: is missing a child element, expected one of <code>, <n>, <qty> (cvc-complex-type.2.4.b)"},
            {"<order ver=\"1\"><id>1</id><state>LOST</state><qty>1</qty></order>", "line 1, column 45, <state>: expected one of \"NEW\", \"DONE\", found \"LOST\" (cvc-enumeration-valid)"},
            {"<order><id>1</id><state>NEW</state><qty>1</qty></order>", "line 1, column 8, <order>: required attribute ver is missing (cvc-complex-type.4)"},
            {"<order ver=\"1\" other=\"2\"><id>1</id><state>NEW</state><qty>1</qty></order>", "line 1, column 26, attribute other of <order>: attribute is not allowed (cvc-complex-type.3.2.2)"},
            {"<order ver=\"x\"><id>1</id><state>NEW</state><qty>1</qty></order>", "line 1, column 16, attribute ver of <order>: expected a value of type integer, found \"x\" (cvc-datatype-valid.1.2.1)"},
            {"<order ver=\"1\"><id>1</id><state>NEW</state><code>ab1</code><qty>1</qty></order>", "line 1, column 60, <code>: does not match the pattern [A-Z]{3}, found \"ab1\" (cvc-pattern-valid)"},
            {"<order ver=\"1\"><id>1</id><state>NEW</state><code>ABCD</code><qty>1</qty></order>", "line 1, column 61, <code>: does not match the pattern [A-Z]{3}, found \"ABCD\" (cvc-pattern-valid)"},
            {"<order ver=\"1\"><id>1</id><state>NEW</state><n>0</n><qty>1</qty></order>", "line 1, column 52, <n>: must be at least 1, found 0 (cvc-minInclusive-valid)"},
            {"<order ver=\"1\"><id>1</id><state>NEW</state><n>10</n><qty>1</qty></order>", "line 1, column 53, <n>: must be less than 10, found 10 (cvc-maxExclusive-valid)"},
            {"<order ver=\"1\"><id>1</id><state>NEW</state><qty>1</qty><qty>2</qty></order>", "line 1, column 61, <qty>: unexpected element, no more child elements are allowed here (cvc-complex-type.2.4.d)"},
            {"<order ver=\"1\">text<id>1</id><state>NEW</state><qty>1</qty></order>", "line 1, column 68, <order>: must not contain text, only child elements (cvc-complex-type.2.3)"},
            {"<invoice/>", "line 1, column 11, <invoice>: element is not declared in the schema (cvc-elt.1.a)"},
        };
        assertRows(ORDER_VALIDATOR, rows);
    }

    @Test
    public void shouldWordEachKindOfFacetAndStructureError() throws Exception {
        String[][] rows = {
            {"<r><d>12.34</d></r>", "line 1, column 16, <d>: must have at most 1 digit after the decimal point, found 2 (cvc-fractionDigits-valid)"},
            {"<r><d>1234</d></r>", "line 1, column 15, <d>: must have at most 3 digits, found 4 (cvc-totalDigits-valid)"},
            {"<r><l>abc</l></r>", "line 1, column 14, <l>: must have a length of 2, found 3 (cvc-length-valid)"},
            {"<r><m>a</m></r>", "line 1, column 12, <m>: must have a length of at least 2, found 1 (cvc-minLength-valid)"},
            {"<r><mx>abc</mx></r>", "line 1, column 16, <mx>: must have a length of at most 2, found 3 (cvc-maxLength-valid)"},
            {"<r><i id=\"x\"/><i id=\"x\"/></r>", "line 1, column 26, attribute id of <i>: ID \"x\" is used more than once (cvc-id.2)"},
            {"<r><i ref=\"nope\"/></r>", "line 1, column 23: IDREF \"nope\" does not match any ID in the document (cvc-id.1)"},
            {"<r><b>maybe</b></r>", "line 1, column 16, <b>: expected a value of type boolean, found \"maybe\" (cvc-datatype-valid.1.2.1)"},
            {"<r><empty>t</empty></r>", "line 1, column 20, <empty>: must be empty (cvc-complex-type.2.1)"},
            {"<r><s a=\"1\">x</s></r>", "line 1, column 13, <s>: has a simple type, so it cannot have the attribute a (cvc-type.3.1.1)"},
            {"<r><s><x/></s></r>", "line 1, column 15, <s>: has a simple type, so it cannot have child elements (cvc-type.3.1.2)"},
            {"<r><lst>1 x</lst></r>", "line 1, column 18, <lst>: expected a value of type integer, found \"x\" (cvc-datatype-valid.1.2.1)"},
            {"<r><fixed>j</fixed></r>", "line 1, column 20, <fixed>: expected the fixed value \"k\", found \"j\" (cvc-elt.5.2.2.2.2)"},
            {"<r f=\"y\"/>", "line 1, column 11, attribute f of <r>: expected the fixed value \"x\", found \"y\" (cvc-complex-type.3.1)"},
            {"<r><a/><a/><a/></r>", "line 1, column 16, <a>: occurs more than 2 times, expected <many> (cvc-complex-type.2.4.e)"},
            {"<r><s>1</s><s>1</s></r>", "line 1, column 20, <r>: the value [1] is repeated, but \"u\" requires it to be unique (cvc-identity-constraint.4.1)"},
            {"<r><many>z</many></r>", "line 1, column 18, <many>: expected one of \"v0\", \"v1\", \"v2\", \"v3\", \"v4\", \"v5\", \"v6\", \"v7\", \"v8\", \"v9\" and 2 more, found \"z\" (cvc-enumeration-valid)"},
        };
        assertRows(FACETS_VALIDATOR, rows);
    }

    @Test
    public void shouldListSeveralErrorsWithTheirLineAndColumn() throws Exception {
        String xml = "<order ver=\"x\" other=\"2\">\n<id>abc</id><state>LOST</state><code>ab12</code><n>12</n><qty>q</qty>text</order>";

        SchemaProblemReport report = ORDER_VALIDATOR.report(xml);

        assertThat(report.text(), is("8 errors:" + NEW_LINE +
            " - line 1, column 26, attribute other of <order>: attribute is not allowed (cvc-complex-type.3.2.2)" + NEW_LINE +
            " - line 1, column 26, attribute ver of <order>: expected a value of type integer, found \"x\" (cvc-datatype-valid.1.2.1)" + NEW_LINE +
            " - line 2, column 13, <id>: expected a value of type integer, found \"abc\" (cvc-datatype-valid.1.2.1)" + NEW_LINE +
            " - line 2, column 32, <state>: expected one of \"NEW\", \"DONE\", found \"LOST\" (cvc-enumeration-valid)" + NEW_LINE +
            " - line 2, column 49, <code>: does not match the pattern [A-Z]{3}, found \"ab12\" (cvc-pattern-valid)" + NEW_LINE +
            " - line 2, column 58, <n>: must be less than 10, found 12 (cvc-maxExclusive-valid)" + NEW_LINE +
            " - line 2, column 70, <qty>: expected a value of type integer, found \"q\" (cvc-datatype-valid.1.2.1)" + NEW_LINE +
            " - line 2, column 82, <order>: must not contain text, only child elements (cvc-complex-type.2.3)"));
        SchemaProblem first = report.getProblems().get(1);
        assertThat(first.getKind(), is(SchemaProblem.Kind.TYPE));
        assertThat(first.getSchemaType(), is(SchemaProblem.SchemaType.XML_SCHEMA));
        assertThat(first.getKeyword(), is("cvc-datatype-valid.1.2.1"));
        assertThat(first.getLocation(), is("line 1, column 26, attribute ver of <order>"));
        assertThat(first.getExpected(), is("integer"));
        assertThat(first.getFound(), is("\"x\""));
        assertThat("only the first error decides", ORDER_VALIDATOR.firstError(xml).text(), is(oneError("line 1, column 26: expected a value of type integer, found \"x\" (cvc-datatype-valid.1.2.1)")));
        assertThat("isValid lists every error", ORDER_VALIDATOR.isValid(xml), is(report.text()));
    }

    @Test
    public void shouldListAtMost25ErrorsAndCountTheRest() throws Exception {
        StringBuilder xml = new StringBuilder("<r>");
        for (int i = 0; i < 100; i++) {
            xml.append("\n<s>").append(i).append("</s><s>").append(i).append("</s>");
        }
        String text = every(FACETS_VALIDATOR, xml.append("</r>").toString());

        assertThat(text, startsWith("100 errors:" + NEW_LINE + " - line 2, column "));
        assertThat(text.split(NEW_LINE).length, is(1 + 25 + 1));
        assertThat(text, endsWith(NEW_LINE + " - 75 more errors not shown"));
        assertThat("the character limit's hint is for JSON only", text, not(containsString("maxJsonSchemaErrorCharacters")));
    }

    @Test
    public void shouldSayWhereADocumentStopsBeingWellFormed() throws Exception {
        String[][] rows = {
            {"<order ver=\"1\"><id>1</id><state>NEW</state><qty>1</qty>", "not well-formed XML at line 1, column 56: an element is not closed before the document ends"},
            {"", "not well-formed XML at line 1, column 1: the document is empty or ends too early"},
            {"not xml", "not well-formed XML at line 1, column 1: there is text before the root element"},
            {"<order ver=\"1\"><id>1</ordr>", "not well-formed XML at line 1, column 23: The element type \"id\" must be terminated by the matching end-tag \"</id>\"."},
        };
        for (String[] row : rows) {
            SchemaProblemReport report = ORDER_VALIDATOR.report(row[0]);
            assertThat(row[0], report.text(), is(oneError(row[1])));
            assertThat(report.getProblems().get(0).getKind(), is(SchemaProblem.Kind.NOT_XML));
            assertThat(ORDER_VALIDATOR.firstError(row[0]).text(), is(oneError(row[1])));
        }
        assertThat(every(ORDER_VALIDATOR, "<order ver=\"1\"/><extra/>"), is("2 errors:" + NEW_LINE +
            " - line 1, column 17, <order>: is missing a child element, expected <id> (cvc-complex-type.2.4.b)" + NEW_LINE +
            " - not well-formed XML at line 1, column 18: there is more than one root element"));
        assertThat("errors before the document stops being well-formed are kept", every(ORDER_VALIDATOR, "<order ver=\"x\"><id>abc</id>"), is("3 errors:" + NEW_LINE +
            " - line 1, column 16, attribute ver of <order>: expected a value of type integer, found \"x\" (cvc-datatype-valid.1.2.1)" + NEW_LINE +
            " - line 1, column 28, <id>: expected a value of type integer, found \"abc\" (cvc-datatype-valid.1.2.1)" + NEW_LINE +
            " - not well-formed XML at line 1, column 28: an element is not closed before the document ends"));
    }

    @Test
    public void shouldSayADeclaredEncodingIsNotSupportedRatherThanNotWellFormed() throws Exception {
        String xml = "<?xml version=\"1.0\" encoding=\"x-unknown\"?><order ver=\"1\"/>";
        String expected = oneError("cannot read the XML, because the encoding it declares, \"x-unknown\", is not supported");

        SchemaProblemReport report = ORDER_VALIDATOR.report(xml);

        assertThat(report.text(), is(expected));
        assertThat(ORDER_VALIDATOR.firstError(xml).text(), is(expected));
        assertThat(report.getProblems().get(0).getKind(), is(SchemaProblem.Kind.NOT_XML));
        assertThat(XmlSchemaProblems.isUnsupportedEncoding(report.getProblems().get(0)), is(true));
        assertThat(XmlSchemaProblems.isUnsupportedEncoding(ORDER_VALIDATOR.report("not xml").getProblems().get(0)), is(false));
    }

    private static String entityExpansions() {
        StringBuilder doctype = new StringBuilder("<!DOCTYPE order [<!ENTITY l0 \"lol\">");
        for (int level = 1; level <= 5; level++) {
            doctype.append("<!ENTITY l").append(level).append(" \"").append(("&l" + (level - 1) + ";").repeat(10)).append("\">");
        }
        return doctype.append("]><order ver=\"1\"><id>&l5;</id></order>").toString();
    }

    @Test
    public void shouldSayADocumentWasRejectedForSecurityRatherThanNotWellFormed() throws Exception {
        String[][] rows = {
            {"<!DOCTYPE order SYSTEM \"http://example.com/order.dtd\"><order ver=\"1\"/>", "XML rejected for security at line 1, column 55: it refers to an external DTD, which MockServer does not read (accessExternalDTD)"},
            {entityExpansions(), "XML rejected for security at line 1, column 1: it passes a limit the JDK's XML parser sets for security, JAXP00010001: The parser has encountered more than \"64000\" entity expansions in this document; this is the limit imposed by the JDK."},
        };
        for (String[] row : rows) {
            for (SchemaProblemReport report : new SchemaProblemReport[]{ORDER_VALIDATOR.report(row[0]), ORDER_VALIDATOR.firstError(row[0])}) {
                assertThat(report.text(), is(oneError(row[1])));
                SchemaProblem problem = report.getProblems().get(0);
                assertThat(problem.getKind(), is(SchemaProblem.Kind.OTHER));
                assertThat(XmlSchemaProblems.isRejectedForSecurity(problem), is(true));
                assertThat("there is nothing more to list", XmlSchemaProblems.stoppedTheParser(report), is(true));
                assertThat(XmlSchemaProblems.firstErrorOnly(report).text(), is(report.text()));
            }
        }

        String namedLikeARestriction = "<order ver=\"1\" accessExternalDTD>";
        SchemaProblemReport notWellFormed = ORDER_VALIDATOR.firstError(namedLikeARestriction);
        assertThat(notWellFormed.getProblems().get(0).getKind(), is(SchemaProblem.Kind.NOT_XML));
        assertThat(XmlSchemaProblems.isRejectedForSecurity(notWellFormed.getProblems().get(0)), is(false));
        SchemaProblemReport invalid = ORDER_VALIDATOR.firstError("<order ver=\"1\"><id>1</id></order>");
        assertThat(XmlSchemaProblems.isRejectedForSecurity(invalid.getProblems().get(0)), is(false));
        assertThat(XmlSchemaProblems.stoppedTheParser(invalid), is(false));
    }

    @Test
    public void shouldQuoteEscapeAndBoundWhatItShows() throws Exception {
        assertThat(every(ORDER_VALIDATOR, "<order ver=\"1\"><id>it's 'quoted' ' is not a valid value for '</id><state>NEW</state><qty>1</qty></order>"),
            is(oneError("line 1, column 67, <id>: expected a value of type integer, found \"it's 'quoted' ' is not a valid value for '\" (cvc-datatype-valid.1.2.1)")));
        assertThat(every(ORDER_VALIDATOR, "<order ver=\"1\"><id>1</id><state>a&#9;b&#x202E;c&#13;</state><qty>1</qty></order>"), containsString("found \"a\\tb\\u202ec\\r\""));
        String longValue = every(ORDER_VALIDATOR, "<order ver=\"1\"><id>1</id><state>" + "x".repeat(5_000) + "</state><qty>1</qty></order>");
        assertThat(longValue, containsString("found a string of 5000 characters"));
        assertThat(longValue.length(), lessThan(300));
        String longName = every(ORDER_VALIDATOR, "<" + "e".repeat(300) + "/>");
        assertThat(longName, containsString("<" + "e".repeat(80) + "...>: element is not declared in the schema"));
        assertThat(longName.length(), lessThan(300));
    }

    @Test
    public void shouldReadALongMessageInLinearTime() throws Exception {
        // a value that repeats the fixed text after it, so a reader that backtracks or rescans would be quadratic
        String value = "' is not a valid value for '".repeat(20_000);
        String xml = "<order ver=\"1\"><id>" + value.replace("'", "&apos;") + "</id><state>NEW</state><qty>1</qty></order>";
        long start = System.nanoTime();
        String text = every(ORDER_VALIDATOR, xml);
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertThat(text, containsString("<id>: expected a value of type integer, found a string of "));
        assertThat(millis, lessThan(5_000L));
    }

    @Test
    public void shouldShowAMessageThatFitsNoTemplateAsXercesWroteIt() {
        assertThat(XmlSchemaProblems.code("cvc-made-up.1: Something new happened to 'a'."), is("cvc-made-up.1"));
        assertThat(XmlSchemaProblems.code("not a code: at all"), is((String) null));
        XmlSchemaProblems.Template template = new XmlSchemaProblems.Template("Value '{0}' is not valid for '{1}'.");
        assertThat(template.match("Value 'a' b' is not valid for 'int'."), is(new String[]{"a' b", "int"}));
        assertThat(template.match("Wert 'a' ist ungültig."), is((String[]) null));
        assertThat("a value may hold the fixed text", template.match("Value 'a' is not valid for 'b' is not valid for 'int'."), is(new String[]{"a' is not valid for 'b", "int"}));
        XmlSchemaProblems.Template valueSecond = new XmlSchemaProblems.Template("Key '{0}' with value '{1}' not found for '{2}'.", 1);
        assertThat(valueSecond.match("Key 'k' with value 'x' with value 'y' not found for 'e'."), is(new String[]{"k", "x' with value 'y", "e"}));
        assertThat(valueSecond.match("Key 'k' not found for 'e'."), is((String[]) null));
    }

    @Test
    public void shouldSayWhatIsWrongWithAnInvalidSchema() {
        String[][] rows = {
            {XS + "><xs:element name=\"a\" type=\"xs:nope\"/></xs:schema>", "the XML schema is invalid, 1 error:" + NEW_LINE + " - line 1, column 93: cannot find \"xs:nope\", the XML Schema namespace has nothing of that name (src-resolve.4.2)"},
            {XS + " xmlns:o=\"urn:other\"><xs:element name=\"a\" type=\"o:t\"/></xs:schema>", "the XML schema is invalid, 1 error:" + NEW_LINE + " - line 1, column 109: cannot find \"o:t\" in the namespace urn:other, which this schema does not import (src-resolve.4.2)"},
            {XS + "><xs:element name=\"a\" type=\"xs:nope\"/><xs:elemnt name=\"b\"/></xs:schema>", "the XML schema is invalid, 2 errors:" + NEW_LINE +
                " - line 1, column 93: cannot find \"xs:nope\", the XML Schema namespace has nothing of that name (src-resolve.4.2)" + NEW_LINE +
                " - line 1, column 114: <xs:elemnt> is not allowed in <xs:schema>: it is unknown, misplaced or repeated (s4s-elt-invalid-content.1)"},
            {XS + "><xs:element name=\"a\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:pattern value=\"[a-\"/></xs:restriction></xs:simpleType></xs:element></xs:schema>",
                "the XML schema is invalid, 1 error:" + NEW_LINE + " - line 1, column 125: the pattern \"[a-\" is not a valid regular expression: unexpected end of the pattern in a character class (InvalidRegex)"},
            {XS + "><xs:element name=\"a\" ref=\"b\" name2=\"c\"/></xs:schema>", "the XML schema is invalid, 2 errors:" + NEW_LINE +
                " - line 1, column 96: <xs:element> cannot have the attribute name2 (s4s-att-not-allowed)" + NEW_LINE +
                " - line 1, column 96: <xs:element> cannot have the attribute ref (s4s-att-not-allowed)"},
            {XS + "><xs:element/></xs:schema>", "the XML schema is invalid, 1 error:" + NEW_LINE + " - line 1, column 69: <xs:element> is missing its required attribute name (s4s-att-must-appear)"},
            {XS + "><xs:element name=\"a\"/><xs:element name=\"a\"/></xs:schema>", "the XML schema is invalid, 1 error:" + NEW_LINE + " - line 1, column 100: two global components are named \"a\" (sch-props-correct.2)"},
            {"<notaschema/>", "the XML schema is invalid, 1 error:" + NEW_LINE + " - line 1, column 14: <notaschema> is not in the XML Schema namespace http://www.w3.org/2001/XMLSchema (s4s-elt-schema-ns)"},
            {"", "the XML schema is invalid, 1 error:" + NEW_LINE + " - not well-formed XML at line 1, column 1: the document is empty or ends too early"},
            {"illegal_xml", "the XML schema is invalid: it must be either an XML schema document or the path of a file ending in .xsd"},
            {"/nonexistent/dir/secret.xsd", "the XML schema is invalid: cannot read the file \"/nonexistent/dir/secret.xsd\", which does not exist or is not readable"},
            {LONG_PATH, "the XML schema is invalid: cannot read the file \"" + LONG_PATH.substring(0, 200) + "...\", which does not exist or is not readable"},
            {XS + "><xs:include schemaLocation=\"http://user:pa55word@127.0.0.1:1/x.xsd\"/><xs:element name=\"c\"/></xs:schema>", "the XML schema is invalid, 1 error:" + NEW_LINE
                + " - XML rejected for security at line 1, column 125: it refers to an external schema, which MockServer does not read (accessExternalSchema)"},
            {null, "the XML schema is invalid: it is missing"},
        };
        for (String[] row : rows) {
            try {
                new XmlSchemaValidator(new MockServerLogger(), row[0]);
                fail("expected " + row[0] + " to be rejected");
            } catch (IllegalArgumentException rejected) {
                // a client error, so a control-plane request that sets the schema is answered 400 with this message
                assertThat(String.valueOf(row[0]), rejected.getMessage(), is(row[1]));
            }
        }
    }

    private static final String LONG_PATH = "/nonexistent/" + "a".repeat(290) + ".xsd";

    private static String deepSchema(int depth, boolean invalid) {
        StringBuilder schema = new StringBuilder(XS + ">");
        for (int i = 0; i < depth; i++) {
            schema.append("<xs:element name=\"e").append(i).append("\"").append(invalid ? " type=\"xs:nope\"" : "").append("><xs:complexType><xs:sequence>");
        }
        for (int i = 0; i < depth; i++) {
            schema.append("</xs:sequence></xs:complexType></xs:element>");
        }
        return schema.append("</xs:schema>").toString();
    }

    private static Throwable compileOnASmallStack(String schema) throws InterruptedException {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread thread = new Thread(null, () -> {
            try {
                new XmlSchemaValidator(new MockServerLogger(), schema);
            } catch (Throwable throwable) {
                thrown.set(throwable);
            }
        }, "small-stack", 256 * 1024);
        thread.start();
        thread.join();
        return thrown.get();
    }

    @Test
    public void shouldSayASchemaNestedTooDeeplyToCheckIsInvalid() throws Exception {
        for (boolean invalid : new boolean[]{true, false}) {
            Throwable thrown = compileOnASmallStack(deepSchema(5_000, invalid));

            assertThat(String.valueOf(thrown), thrown instanceof IllegalArgumentException, is(true));
            assertThat(thrown.getMessage(), is("the XML schema is invalid: it is nested too deeply to check: flatten it, for example by declaring the nested types as named top-level types"));
        }
        // the shared factory is still usable
        assertThat(compileOnASmallStack(deepSchema(3, false)), is((Throwable) null));
        assertThat(compileOnASmallStack(deepSchema(3, true)).getMessage(), startsWith("the XML schema is invalid, 3 errors:"));
    }

    @Test
    public void shouldEscapeAndShortenAFailureItDidNotWordItself() {
        String reason = XmlSchemaValidator.reason(new IllegalStateException("bad\u0007" + "x".repeat(300)));

        assertThat(reason, is("bad\\u0007" + "x".repeat(196) + "..."));
    }

    @Test
    public void shouldNameTheKeyAndTheValueThatHasNoMatchingKey() throws Exception {
        XmlSchemaValidator validator = new XmlSchemaValidator(new MockServerLogger(), XS + "><xs:element name=\"r\"><xs:complexType><xs:sequence>"
            + "<xs:element name=\"k\" type=\"xs:string\" maxOccurs=\"unbounded\"/><xs:element name=\"ref\" type=\"xs:string\" maxOccurs=\"unbounded\"/>"
            + "</xs:sequence></xs:complexType>"
            + "<xs:key name=\"kk\"><xs:selector xpath=\"k\"/><xs:field xpath=\".\"/></xs:key>"
            + "<xs:keyref name=\"kr\" refer=\"kk\"><xs:selector xpath=\"ref\"/><xs:field xpath=\".\"/></xs:keyref>"
            + "</xs:element></xs:schema>");

        // the value holds the template's own text, so only knowing which placeholder is the value finds where it ends
        assertThat(every(validator, "<r><k>a</k><ref>a' with value 'b</ref></r>"), is(oneError("line 1, column 43, <r>: no key \"kr\" has the value \"a' with value 'b\" (cvc-identity-constraint.4.3)")));
    }

    @Test
    public void shouldGiveEachProblemAKindAndTheSchemaType() throws Exception {
        List<SchemaProblem> problems = FACETS_VALIDATOR.report("<r f=\"y\"><d>12.34</d><b>maybe</b><empty>t</empty><many>z</many></r>").getProblems();
        assertThat(problems.get(0).getKind(), is(SchemaProblem.Kind.CONST));
        assertThat(problems.get(1).getKind(), is(SchemaProblem.Kind.RANGE));
        assertThat(problems.get(2).getKind(), is(SchemaProblem.Kind.TYPE));
        assertThat(problems.get(3).getKind(), is(SchemaProblem.Kind.NOT_ALLOWED));
        assertThat(problems.get(4).getKind(), is(SchemaProblem.Kind.ENUM));
        for (SchemaProblem problem : problems) {
            assertThat(problem.getSchemaType(), is(SchemaProblem.SchemaType.XML_SCHEMA));
        }
    }
}
