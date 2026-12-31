package org.mockserver.validator.xmlschema;

import org.mockserver.file.FileReader;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.ObjectWithReflectiveEqualsHashCodeToString;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.Validator;
import org.slf4j.event.Level;
import org.xml.sax.SAXException;
import org.xml.sax.SAXNotRecognizedException;
import org.xml.sax.SAXNotSupportedException;

import javax.xml.XMLConstants;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog;

/**
 * @author jamesdbloom
 */
public class XmlSchemaValidator extends ObjectWithReflectiveEqualsHashCodeToString implements Validator<String> {

    private static final String INVALID_SCHEMA = "the XML schema is invalid";
    static final String TOO_DEEP = "it is nested too deeply to check: flatten it, for example by declaring the nested types as named top-level types";
    private static SchemaFactory schemaFactory;
    private final MockServerLogger mockServerLogger;
    private final Schema schema;

    public XmlSchemaValidator(MockServerLogger mockServerLogger, String schema) {
        this(mockServerLogger, schema, null);
    }

    /**
     * @throws IllegalArgumentException when {@code schema} is not a valid XML schema, with a message that lists its
     *                                  errors, so a control-plane request that sets it is answered 400 with that message
     */
    public XmlSchemaValidator(MockServerLogger mockServerLogger, String schema, String sourceUri) {
        this.mockServerLogger = mockServerLogger;
        Compiled compiled = compile(schema, sourceUri);
        if (compiled.schema == null) {
            String message = INVALID_SCHEMA + (compiled.problems != null ? ", " + compiled.problems.text() : ": " + compiled.reason);
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("{}")
                    .setArguments(message)
                    .setThrowable(compiled.cause)
            );
            throw new IllegalArgumentException(message, compiled.cause);
        }
        this.schema = compiled.schema;
    }

    /**
     * The schema compiled, or why it cannot be: its errors as a report, or a reason when it was not parsed.
     */
    private static final class Compiled {
        private final Schema schema;
        private final SchemaProblemReport problems;
        private final String reason;
        private final Exception cause;

        private Compiled(Schema schema, SchemaProblemReport problems, String reason, Exception cause) {
            this.schema = schema;
            this.problems = problems;
            this.reason = reason;
            this.cause = cause;
        }
    }

    private static Compiled compile(String schema, String sourceUri) {
        // every error is collected, but the schema is still rejected when there is any, as when parsing stopped at the first
        XmlSchemaProblems.Collector errors = XmlSchemaProblems.schemaErrors();
        Schema parsed = null;
        try {
            synchronized (XmlSchemaValidator.class) {
                if (schemaFactory == null) {
                    schemaFactory = buildSchemaFactory();
                }
                schemaFactory.setErrorHandler(errors);
                try {
                    parsed = newSchema(schema, sourceUri);
                } finally {
                    schemaFactory.setErrorHandler(null);
                }
            }
        } catch (SAXException | IOException e) {
            errors.stoppedBy(e);
        } catch (Exception e) {
            return new Compiled(null, null, reason(e), e);
        } catch (StackOverflowError e) {
            // the factory stays usable; the error is not kept as the cause, since its thousand-frame trace would flood the log
            return new Compiled(null, null, TOO_DEEP, null);
        }
        if (errors.found()) {
            return new Compiled(null, errors.report(), null, errors.firstException());
        }
        return parsed != null ? new Compiled(parsed, null, null, null) : new Compiled(null, null, reason(null), null);
    }

    private static Schema newSchema(String schema, String sourceUri) throws SAXException, IOException {
        if (schema == null) {
            throw new Unusable("it is missing");
        }
        if (schema.trim().endsWith(">") || isBlank(schema)) {
            return schemaFactory.newSchema(new StreamSource(new StringReader(schema), sourceUri));
        } else if (schema.trim().endsWith(".xsd")) {
            String systemId = resolveSchemaUri(schema);
            Reader reader;
            try {
                reader = FileReader.openReaderToFileFromClassPathOrPath(schema);
            } catch (FileNotFoundException notFound) {
                // the path as written, not the JDK's message, which gives the canonical path and why it cannot be opened
                throw new Unusable("cannot read the file " + SchemaProblems.quote(SchemaProblems.shorten(schema, SchemaProblems.MAX_LOCATION_CHARACTERS)) + ", which does not exist or is not readable");
            }
            return schemaFactory.newSchema(new StreamSource(reader, systemId));
        } else {
            throw new Unusable("it must be either an XML schema document or the path of a file ending in .xsd");
        }
    }

    /**
     * Why a schema cannot be used, worded by MockServer and already bounded, so it is shown whole.
     */
    private static final class Unusable extends IllegalArgumentException {
        private Unusable(String reason) {
            super(reason);
        }
    }

    static String reason(Exception failure) {
        if (failure == null || isBlank(failure.getMessage())) {
            return "it cannot be read";
        }
        if (failure instanceof Unusable) {
            return failure.getMessage();
        }
        return escapeControlCharactersForLog(SchemaProblems.shorten(failure.getMessage(), SchemaProblems.MAX_MESSAGE_CHARACTERS));
    }

    /**
     * Why {@code schema} cannot be compiled, with the problems the constructor's message lists, or one problem giving
     * its reason; compiled as the constructor compiles it, logging nothing.
     *
     * @return a valid report when it compiles; otherwise its problems, and in {@code getErrorCount()} how many in all
     */
    public static SchemaProblemReport compileProblems(String schema, String sourceUri) {
        Compiled compiled = compile(schema, sourceUri);
        if (compiled.schema != null) {
            return SchemaProblemReport.valid();
        }
        return compiled.problems != null ? compiled.problems : SchemaProblemReport.of(SchemaProblem.problem(SchemaProblem.Kind.SCHEMA_INVALID, compiled.reason).schemaType(SchemaProblem.SchemaType.XML_SCHEMA).build());
    }

    private static String resolveSchemaUri(String schemaPath) {
        java.net.URL resource = XmlSchemaValidator.class.getClassLoader().getResource(schemaPath);
        if (resource != null) {
            return resource.toExternalForm();
        }
        java.io.File file = new java.io.File(schemaPath);
        if (file.exists()) {
            return file.toURI().toString();
        }
        return schemaPath;
    }

    private static SchemaFactory buildSchemaFactory() throws SAXNotRecognizedException, SAXNotSupportedException {
        SchemaFactory schemaFactory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
        schemaFactory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        schemaFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        schemaFactory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "file");
        return schemaFactory;
    }

    /**
     * @return an empty string when {@code xml} is valid, otherwise every error it has (see {@link #report})
     */
    @Override
    public String isValid(String xml) {
        try {
            // a missing document is invalid, as an empty one is
            return report(xml == null ? "" : xml).text();
        } catch (Exception e) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("exception validating XML")
                    .setThrowable(e)
            );
            return SchemaProblemReport.of(XmlSchemaProblems.undecided(e)).text();
        }
    }

    /**
     * As {@link #firstError(String)}, as text.
     *
     * @return an empty string when {@code xml} is valid, otherwise why it is invalid
     * @throws Exception when the validation itself fails, so {@code xml} is neither valid nor invalid
     */
    public String validate(String xml) throws Exception {
        return firstError(xml).text();
    }

    /**
     * Validates {@code xml}, stopping at its first error, so this decides whether it is valid; a validation that
     * fails without deciding, for example from an error inside the parser, throws rather than reporting the document
     * invalid.
     *
     * @return a valid report, or one holding the first error
     * @throws Exception when the validation itself fails, so {@code xml} is neither valid nor invalid
     */
    public SchemaProblemReport firstError(String xml) throws Exception {
        try {
            newValidator().validate(new StreamSource(new ByteArrayInputStream(xml.getBytes(UTF_8))));
            return SchemaProblemReport.valid();
        } catch (SAXException | IOException e) {
            // the input is in memory, so an IOException comes from the document, such as an unsupported encoding
            return SchemaProblemReport.of(XmlSchemaProblems.firstError(e));
        }
    }

    /**
     * As {@link #report(String, BooleanSupplier)}, until the thread is interrupted.
     */
    public SchemaProblemReport report(String xml) throws Exception {
        return report(xml, () -> false);
    }

    /**
     * Validates {@code xml} to its end, to an error that stops the parser, or to its
     * {@value XmlSchemaProblems#MAX_ERRORS_COUNTED}th error, listing up to
     * {@link SchemaProblemReport#MAX_PROBLEMS_SHOWN} errors with their line and column and counting the rest. It is
     * valid exactly when {@link #firstError(String)} finds it valid, but costs more when it is not, so a caller that
     * needs only the decision should use that.
     *
     * @param stop true once the caller no longer wants the errors; it and the thread's interrupt status are checked
     *             at each error and each block of {@code xml} read, so the validation then stops promptly
     * @throws CancellationException when it stopped for {@code stop} or an interrupt
     * @throws Exception             when the validation fails before finding any error, so {@code xml} is neither
     *                               valid nor invalid
     */
    public SchemaProblemReport report(String xml, BooleanSupplier stop) throws Exception {
        XmlSchemaProblems.Collector errors = XmlSchemaProblems.documentErrors(stop);
        try {
            javax.xml.validation.Validator validator = newValidator();
            validator.setErrorHandler(errors);
            validator.validate(new StreamSource(errors.watch(new ByteArrayInputStream(xml.getBytes(UTF_8)))));
        } catch (SAXException | IOException e) {
            errors.stoppedBy(e);
        } catch (RuntimeException | StackOverflowError e) {
            // once an error is found the document is invalid, as when validation stopped at that error
            if (!errors.found() && !errors.wasCancelled()) {
                throw e;
            }
        }
        if (errors.wasCancelled()) {
            throw new CancellationException("listing every XML error stopped, because its caller no longer wanted them");
        }
        return errors.report();
    }

    private javax.xml.validation.Validator newValidator() throws SAXNotRecognizedException, SAXNotSupportedException {
        javax.xml.validation.Validator validator = schema.newValidator();
        validator.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        validator.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        return validator;
    }
}
