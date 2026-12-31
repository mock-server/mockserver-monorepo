package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;

import javax.xml.XMLConstants;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import javax.xml.validation.Validator;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.util.function.BooleanSupplier;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;
import static org.mockserver.testing.AllocationMeasurement.assumeC1Only;

/**
 * A document that matches an XML schema costs what the JDK's validation of it costs, and not one byte more, whatever
 * the context: describing errors costs only when there are errors.
 */
public class XmlSchemaMatcherCostTest {

    private static final String SCHEMA = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\">"
        + "<xs:element name=\"order\"><xs:complexType><xs:sequence>"
        + "<xs:element name=\"id\" type=\"xs:int\"/>"
        + "<xs:element name=\"state\"><xs:simpleType><xs:restriction base=\"xs:string\"><xs:enumeration value=\"NEW\"/><xs:enumeration value=\"DONE\"/></xs:restriction></xs:simpleType></xs:element>"
        + "</xs:sequence><xs:attribute name=\"ver\" type=\"xs:int\" use=\"required\"/></xs:complexType></xs:element></xs:schema>";
    private static final String XML = "<order ver=\"1\"><id>7</id><state>NEW</state></order>";
    private static final int OPERATIONS = 5_000;
    // the least of several interleaved measurements per arm: background work can only add bytes, never remove the
    // code's own, so the minimum is the code's cost and an injected allocation still fails
    private static final int ATTEMPTS = 5;
    private static final long TOLERANCE_BYTES = 8;

    // no timeout, so validation runs on this thread: the pool hand-off allocates a varying few bytes per call
    private final MockServerLogger mockServerLogger = new MockServerLogger(Configuration.configuration().regexMatchingTimeoutMillis(0L), XmlSchemaMatcherCostTest.class);

    @Test
    public void shouldMatchAtTheCostOfTheJdkValidationAlone() throws Exception {
        XmlSchemaMatcher matcher = new XmlSchemaMatcher(mockServerLogger, SCHEMA);
        Schema schema = schemaAsTheValidatorBuildsIt();
        MatchDifference detailed = new MatchDifference(true, request()).currentField(MatchDifference.Field.BODY);
        MatchDifference diagnostic = new MatchDifference(true, request()).suppressMatchResultLogging().currentField(MatchDifference.Field.BODY);
        MatchDifference listing = new MatchDifference(true, request()).suppressMatchResultLogging().listEveryError().currentField(MatchDifference.Field.BODY);

        assertSameCost(() -> matcher.matches(null, XML), () -> validate(schema));
        assertSameCost(() -> matcher.matches(detailed, XML), () -> validate(schema));
        assertSameCost(() -> matcher.matches(diagnostic, XML), () -> validate(schema));
        assertSameCost(() -> matcher.matches(listing, XML), () -> validate(schema));
    }

    private static Schema schemaAsTheValidatorBuildsIt() throws Exception {
        SchemaFactory schemaFactory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
        schemaFactory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        schemaFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        schemaFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "file");
        return schemaFactory.newSchema(new StreamSource(new StringReader(SCHEMA)));
    }

    private static boolean validate(Schema schema) {
        try {
            Validator validator = schema.newValidator();
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            validator.validate(new StreamSource(new ByteArrayInputStream(XML.getBytes(UTF_8))));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void assertSameCost(BooleanSupplier matcher, BooleanSupplier library) {
        // C2 inlines the two arms differently, so escape analysis can remove an object in one and keep it in the other
        assumeC1Only("the matcher's cost against the JDK validation alone");
        for (int warmUp = 0; warmUp < 3; warmUp++) {
            perOperation(matcher);
            perOperation(library);
        }
        long withMatcher = Long.MAX_VALUE;
        long withLibrary = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            withMatcher = Math.min(withMatcher, perOperation(matcher));
            withLibrary = Math.min(withLibrary, perOperation(library));
        }
        assertThat("bytes per match through the matcher (" + withMatcher + ") beyond the JDK validation alone (" + withLibrary + ")", withMatcher - withLibrary, lessThan(TOLERANCE_BYTES));
    }

    private static long perOperation(BooleanSupplier operation) {
        long before = allocatedBytes();
        for (int i = 0; i < OPERATIONS; i++) {
            if (!operation.getAsBoolean()) {
                throw new AssertionError("expected a match");
            }
        }
        long perOperation = (allocatedBytes() - before) / OPERATIONS;
        assertThat(perOperation > 0, is(true));
        return perOperation;
    }
}
