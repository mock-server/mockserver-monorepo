package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.xmlschema.XmlSchemaValidator;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import javax.xml.validation.Validator;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.matchers.NotMatcher.notMatcher;
import static org.mockserver.model.HttpRequest.request;

/**
 * Collecting every error, and the new wording, must not change which documents are valid or which schemas are
 * accepted: over a corpus of schemas and documents, every way of checking a document gives the verdict that
 * validation stopping at the first error, as the validator did before, gives.
 */
public class XmlSchemaVerdictDifferentialTest {

    private static final String XS = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"";

    static final String ORDER = XS + ">"
        + "<xs:element name=\"order\"><xs:complexType><xs:sequence>"
        + "<xs:element name=\"id\" type=\"xs:int\"/>"
        + "<xs:element name=\"state\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:enumeration value=\"NEW\"/><xs:enumeration value=\"DONE\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"code\" minOccurs=\"0\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:pattern value=\"[A-Z]{3}\"/><xs:maxLength value=\"3\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"n\" minOccurs=\"0\"><xs:simpleType><xs:restriction base=\"xs:int\"><xs:minInclusive value=\"1\"/><xs:maxExclusive value=\"10\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"qty\" type=\"xs:int\"/>"
        + "</xs:sequence><xs:attribute name=\"ver\" type=\"xs:int\" use=\"required\"/></xs:complexType></xs:element></xs:schema>";

    static final String FACETS = XS + ">"
        + "<xs:element name=\"r\"><xs:complexType><xs:sequence>"
        + "<xs:element name=\"d\" minOccurs=\"0\"><xs:simpleType><xs:restriction base=\"xs:decimal\"><xs:totalDigits value=\"3\"/><xs:fractionDigits value=\"1\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"l\" minOccurs=\"0\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:length value=\"2\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"m\" minOccurs=\"0\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:minLength value=\"2\"/></xs:restriction></xs:simpleType></xs:element>"
        + "<xs:element name=\"i\" minOccurs=\"0\" maxOccurs=\"unbounded\"><xs:complexType><xs:attribute name=\"id\" type=\"xs:ID\"/><xs:attribute name=\"ref\" type=\"xs:IDREF\"/></xs:complexType></xs:element>"
        + "<xs:element name=\"b\" minOccurs=\"0\" type=\"xs:boolean\"/>"
        + "<xs:element name=\"t\" minOccurs=\"0\" type=\"xs:dateTime\"/>"
        + "<xs:element name=\"empty\" minOccurs=\"0\"><xs:complexType/></xs:element>"
        + "<xs:element name=\"s\" minOccurs=\"0\" type=\"xs:string\"/>"
        + "<xs:element name=\"lst\" minOccurs=\"0\"><xs:simpleType><xs:list itemType=\"xs:int\"/></xs:simpleType></xs:element>"
        + "<xs:element name=\"fixed\" minOccurs=\"0\" type=\"xs:string\" fixed=\"k\"/>"
        + "<xs:element name=\"a\" minOccurs=\"0\" maxOccurs=\"2\" type=\"xs:string\"/>"
        + "<xs:any minOccurs=\"0\" processContents=\"strict\" namespace=\"urn:any\"/>"
        + "</xs:sequence><xs:attribute name=\"f\" fixed=\"x\"/></xs:complexType>"
        + "<xs:unique name=\"u\"><xs:selector xpath=\"s\"/><xs:field xpath=\".\"/></xs:unique>"
        + "</xs:element></xs:schema>";

    static final String NAMESPACED = XS + " targetNamespace=\"urn:x\" xmlns=\"urn:x\" elementFormDefault=\"qualified\">"
        + "<xs:element name=\"r\"><xs:complexType><xs:sequence><xs:element name=\"a\" type=\"xs:int\"/></xs:sequence></xs:complexType></xs:element></xs:schema>";

    static final String LAX = XS + "><xs:element name=\"value\" type=\"xs:string\"/></xs:schema>";

    private static final String[] SCHEMAS = {ORDER, FACETS, NAMESPACED, LAX};

    private static final String[] DOCUMENTS = {
        // valid
        "<order ver=\"1\"><id>1</id><state>NEW</state><qty>1</qty></order>",
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<order ver=\"1\">\n  <id>1</id>\n  <state>DONE</state>\n  <code>ABC</code>\n  <n>9</n>\n  <qty>-5</qty>\n</order>",
        "\uFEFF<order ver=\"1\"><id>1</id><state>NEW</state><qty>1</qty></order>",
        "<order ver=\"1\"><!-- comment --><id> 1 </id><state>NEW</state><?pi x?><qty>1</qty></order>",
        "<r/>",
        "<r f=\"x\"><d>1.5</d><l>ab</l><m>abc</m><i id=\"a\"/><i ref=\"a\"/><b>true</b><t>2026-12-30T10:00:00Z</t><empty/><s>one</s><s>two</s><lst>1 2 3</lst><fixed>k</fixed><a/><a/></r>",
        "<r xmlns=\"urn:x\"><a>1</a></r>",
        "<x:r xmlns:x=\"urn:x\"><x:a>2</x:a></x:r>",
        "<value>anything at all</value>",
        "<value><![CDATA[<not>markup</not>]]></value>",
        // one validity error of each kind
        "<order ver=\"1\"><id>abc</id><state>NEW</state><qty>1</qty></order>",
        "<order ver=\"1\"><id>1</id><state>NEW</state><foo/><qty>1</qty></order>",
        "<order ver=\"1\"><id>1</id><state>NEW</state></order>",
        "<order ver=\"1\"><id>1</id><state>LOST</state><qty>1</qty></order>",
        "<order><id>1</id><state>NEW</state><qty>1</qty></order>",
        "<order ver=\"1\" other=\"2\"><id>1</id><state>NEW</state><qty>1</qty></order>",
        "<order ver=\"1\"><id>1</id><state>NEW</state><code>ab1</code><qty>1</qty></order>",
        "<order ver=\"1\"><id>1</id><state>NEW</state><code>ABCD</code><qty>1</qty></order>",
        "<order ver=\"1\"><id>1</id><state>NEW</state><n>0</n><qty>1</qty></order>",
        "<order ver=\"1\"><id>1</id><state>NEW</state><n>10</n><qty>1</qty></order>",
        "<order ver=\"1\"><id>1</id><state>NEW</state><qty>1</qty><qty>2</qty></order>",
        "<order ver=\"1\">text<id>1</id><state>NEW</state><qty>1</qty></order>",
        "<invoice/>",
        "<r><d>12.34</d></r>",
        "<r><d>1234</d></r>",
        "<r><l>abc</l></r>",
        "<r><m>a</m></r>",
        "<r><i id=\"x\"/><i id=\"x\"/></r>",
        "<r><i ref=\"nope\"/></r>",
        "<r><b>maybe</b></r>",
        "<r><t>now</t></r>",
        "<r><empty>t</empty></r>",
        "<r><empty><x/></empty></r>",
        "<r><s a=\"1\">x</s></r>",
        "<r><s><x/></s></r>",
        "<r><lst>1 x</lst></r>",
        "<r><fixed>j</fixed></r>",
        "<r f=\"y\"/>",
        "<r><a/><a/><a/></r>",
        "<r><s>1</s><s>1</s></r>",
        "<r><q:z xmlns:q=\"urn:any\"/></r>",
        "<r xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"><s xsi:nil=\"true\"/></r>",
        "<r xmlns=\"urn:x\"><a>x</a></r>",
        "<r xmlns=\"urn:y\"><a>1</a></r>",
        "<r><a>1</a></r>",
        "<value><child/></value>",
        "<other/>",
        // several errors
        "<order ver=\"x\" other=\"2\">\n<id>abc</id><state>LOST</state><code>ab12</code><n>12</n><qty>q</qty>text</order>",
        "<r><d>12.34</d><l>abc</l><m>a</m><i id=\"x\"/><i id=\"x\" ref=\"nope\"/><b>maybe</b><t>now</t><empty>t</empty><s a=\"1\">x</s><lst>1 x</lst></r>",
        manyErrors(100),
        manyErrors(3),
        // an error, then the document stops being well-formed
        "<order ver=\"x\"><id>abc</id>",
        "<order ver=\"1\"><id>abc</id><state>NEW</state><qty>1</qty></order><extra/>",
        "<order ver=\"1\"><id>abc</id><state>NEW</state><qty>1</qty></ordr>",
        // not well-formed
        "<order ver=\"1\"><id>1</id><state>NEW</state><qty>1</qty>",
        "not xml",
        "<order ver=\"1\"></order></order>",
        "<order ver=\"1\" ver=\"2\"/>",
        "<r>\u0001</r>",
        "<r>&undefined;</r>",
        "<?xml version=\"1.0\" encoding=\"x-unknown\"?><value>a</value>",
        "<?xml version=\"1.0\" encoding=\"UTF-16\"?><value>a</value>",
        "<!DOCTYPE value SYSTEM \"http://localhost:1/never.dtd\"><value>a</value>",
        "<!DOCTYPE value [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><value>&e;</value>",
        "<!DOCTYPE value [<!ENTITY e \"expanded\">]><value>&e;</value>",
        "<value>a</value>trailing",
        " ",
        "<",
        // values with quotes, control characters and long text
        "<order ver=\"1\"><id>it's 'quoted' ' is not a valid value for '</id><state>NEW</state><qty>1</qty></order>",
        "<order ver=\"1\"><id>&#9;tab&#10;newline</id><state>it's</state><qty>1</qty></order>",
        "<order ver=\"1\"><id>" + "9".repeat(5_000) + "</id><state>" + "x".repeat(5_000) + "</state><qty>1</qty></order>",
        "<" + "e".repeat(300) + "/>",
    };

    private static final String[] INVALID_OR_ODD_SCHEMAS = {
        XS + "><xs:element name=\"a\" type=\"xs:nope\"/></xs:schema>",
        XS + "><xs:element name=\"a\" type=\"xs:nope\"/><xs:elemnt name=\"b\"/></xs:schema>",
        XS + "><xs:element name=\"a\"",
        XS + "><xs:element name=\"a\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:pattern value=\"[a-\"/></xs:restriction></xs:simpleType></xs:element></xs:schema>",
        XS + "><xs:element name=\"a\" ref=\"b\" name2=\"c\"/></xs:schema>",
        XS + "><xs:element name=\"a\"><xs:complexType><xs:sequence><xs:element ref=\"missing\"/></xs:sequence></xs:complexType></xs:element></xs:schema>",
        XS + "><xs:element/></xs:schema>",
        XS + "><xs:element name=\"a\"/><xs:element name=\"a\"/></xs:schema>",
        XS + "><xs:import namespace=\"urn:q\" schemaLocation=\"nope.xsd\"/><xs:element name=\"a\"/></xs:schema>",
        XS + "><xs:include schemaLocation=\"http://localhost:1/never.xsd\"/><xs:element name=\"a\"/></xs:schema>",
        XS + " targetNamespace=\"urn:x\"><xs:element name=\"a\" type=\"b\"/></xs:schema>",
        XS + "><xs:annotation><xs:documentation>docs</xs:documentation></xs:annotation><xs:element name=\"a\"/></xs:schema>",
        XS + "/>",
        "<notaschema/>",
        "<xs:schema xmlns:xs=\"urn:not-xsd\"/>",
        "",
        "   ",
        "<!DOCTYPE xs:schema SYSTEM \"http://localhost:1/never.dtd\">" + XS + "/>",
        "not xml at all>",
        ORDER,
        FACETS,
        NAMESPACED,
        LAX,
    };

    private static String manyErrors(int count) {
        StringBuilder xml = new StringBuilder("<r>");
        for (int i = 0; i < count; i++) {
            xml.append("<b>no").append(i).append("</b>");
        }
        return xml.append("</r>").toString();
    }

    // the validator before collecting errors: the schema factory, and a validator with no error handler, so both
    // stop at the first error
    private static SchemaFactory schemaFactoryAsBefore() throws SAXException {
        SchemaFactory schemaFactory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
        schemaFactory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        schemaFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        schemaFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "file");
        return schemaFactory;
    }

    private static boolean schemaAcceptedAsBefore(String schema) {
        try {
            schemaFactoryAsBefore().newSchema(new StreamSource(new StringReader(schema)));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean validAsBefore(Schema schema, String xml) throws Exception {
        try {
            Validator validator = schema.newValidator();
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            validator.validate(new StreamSource(new ByteArrayInputStream(xml.getBytes(UTF_8))));
            return true;
        } catch (SAXException | IOException e) {
            return false;
        }
    }

    @Test
    public void shouldGiveEveryDocumentTheVerdictThatStoppingAtTheFirstErrorGives() throws Exception {
        List<String> disagreements = new ArrayList<>();
        int valid = 0;
        int invalid = 0;
        for (String schemaText : SCHEMAS) {
            Schema schema = schemaFactoryAsBefore().newSchema(new StreamSource(new StringReader(schemaText)));
            XmlSchemaValidator validator = new XmlSchemaValidator(new MockServerLogger(), schemaText);
            for (String document : DOCUMENTS) {
                boolean expected = validAsBefore(schema, document);
                if (expected) {
                    valid++;
                } else {
                    invalid++;
                }
                check(disagreements, "firstError", schemaText, document, expected, validator.firstError(document).isValid());
                check(disagreements, "validate", schemaText, document, expected, validator.validate(document).isEmpty());
                check(disagreements, "report", schemaText, document, expected, validator.report(document).isValid());
                check(disagreements, "isValid", schemaText, document, expected, validator.isValid(document).isEmpty());
                boolean matchExpected = expected && !document.trim().isEmpty();
                for (long timeoutMillis : new long[]{0L, 5_000L}) {
                    MockServerLogger logger = new MockServerLogger(configuration().regexMatchingTimeoutMillis(timeoutMillis), XmlSchemaVerdictDifferentialTest.class);
                    for (MatchDifference context : contexts()) {
                        long mark = MatchIndeterminacy.mark();
                        check(disagreements, "matcher " + timeoutMillis + "ms " + describe(context), schemaText, document, matchExpected,
                            new XmlSchemaMatcher(logger, schemaText).matches(context, document));
                        check(disagreements, "decided " + timeoutMillis + "ms " + describe(context), schemaText, document, false, MatchIndeterminacy.since(mark));
                    }
                    for (MatchDifference context : contexts()) {
                        check(disagreements, "negated matcher " + timeoutMillis + "ms " + describe(context), schemaText, document, !matchExpected,
                            notMatcher(new XmlSchemaMatcher(logger, schemaText)).matches(context, document));
                    }
                }
            }
        }
        assertThat("both verdicts are in the corpus", valid, greaterThan(10));
        assertThat("both verdicts are in the corpus", invalid, greaterThan(100));
        assertThat(disagreements, is(empty()));
    }

    @Test
    public void shouldAcceptExactlyTheSchemasThatStoppingAtTheFirstErrorAccepts() {
        List<String> disagreements = new ArrayList<>();
        int accepted = 0;
        for (String schema : INVALID_OR_ODD_SCHEMAS) {
            boolean expected = schemaAcceptedAsBefore(schema);
            boolean actual;
            try {
                new XmlSchemaValidator(new MockServerLogger(), schema);
                actual = true;
            } catch (RuntimeException rejected) {
                actual = false;
            }
            if (expected) {
                accepted++;
            }
            if (actual != expected) {
                disagreements.add((expected ? "accepted" : "rejected") + " before, " + (actual ? "accepted" : "rejected") + " now: " + schema);
            }
        }
        assertThat("both verdicts are in the corpus", accepted, greaterThan(4));
        assertThat("both verdicts are in the corpus", INVALID_OR_ODD_SCHEMAS.length - accepted, greaterThan(10));
        assertThat(disagreements, is(empty()));
    }

    private static List<MatchDifference> contexts() {
        return Arrays.asList(
            null,
            new MatchDifference(false, request()),
            new MatchDifference(true, request()).currentField(MatchDifference.Field.BODY),
            new MatchDifference(true, request()).suppressMatchResultLogging().currentField(MatchDifference.Field.BODY),
            new MatchDifference(true, request()).suppressMatchResultLogging().listEveryError().currentField(MatchDifference.Field.BODY)
        );
    }

    private static String describe(MatchDifference context) {
        if (context == null) {
            return "without a context";
        }
        return context.listsEveryError() ? "listing" : context.isDiagnosticOnly() ? "diagnostic" : context.keepsSchemaProblems() ? "detailed" : "plain";
    }

    private static void check(List<String> disagreements, String how, String schema, String document, boolean expected, boolean actual) {
        if (expected != actual) {
            disagreements.add(how + ": expected " + expected + " for " + abbreviate(document) + " against " + abbreviate(schema));
        }
    }

    private static String abbreviate(String text) {
        return text.length() > 120 ? text.substring(0, 120) + "..." : text;
    }
}
