package org.mockserver.validator.xmlschema;

import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblem.Kind;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.xml.XMLConstants;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog;
import static org.mockserver.validator.SchemaProblems.MAX_ENUM_VALUES;
import static org.mockserver.validator.SchemaProblems.MAX_MESSAGE_CHARACTERS;
import static org.mockserver.validator.SchemaProblems.MAX_VALUE_CHARACTERS;
import static org.mockserver.validator.SchemaProblems.shorten;

/**
 * {@link SchemaProblem}s from the JDK's XML Schema validator (Xerces). Its errors carry a line and column but no
 * structured arguments, so each {@code cvc-*} or schema message is read against the English template it was
 * formatted from, by fixed text rather than a regular expression, and said as a plain sentence that keeps the code
 * at the end for search. A message that fits no template, such as one formatted for another locale, is shown as
 * Xerces wrote it, shortened and escaped. The wording never affects whether a document is valid.
 */
public final class XmlSchemaProblems {

    private static final String NEVER_MATCHES = "so it never matches, even when negated";
    private static final String FIRST_ERROR_ONLY = "checking stops at the first error, so there may be more";
    private static final String NOT_ALL_LISTED = "only the first error is shown, because listing every error did not finish";
    private static final String XSI_NAMESPACE_PREFIX = "http://www.w3.org/2001/XMLSchema-instance,";
    private static final String ACCESS_EXTERNAL_DTD = "accessExternalDTD";
    private static final String ACCESS_EXTERNAL_SCHEMA = "accessExternalSchema";
    private static final String JDK_LIMIT_CODE = "JAXP";
    static final String UNSUPPORTED_ENCODING = "encoding";
    /**
     * A listing stops once it has found this many errors: Xerces's own work for each error grows with the depth of
     * the element it is in, so the cost of finding every error in a deeply nested document grows with the square
     * of its size.
     */
    static final int MAX_ERRORS_COUNTED = SchemaProblemReport.MAX_PROBLEMS_SHOWN + 100;
    // also counts the errors Xerces repeats or restates, which are not counted as problems
    static final int MAX_ERRORS_READ = 4 * MAX_ERRORS_COUNTED;
    private static final Map<String, Template[]> TEMPLATES = new HashMap<>();
    private static final Map<String, String> NOT_WELL_FORMED = new HashMap<>();

    static {
        template("cvc-attribute.3", "The value '{2}' of attribute '{1}' on element '{0}' is not valid with respect to its type, '{3}'.");
        template("cvc-attribute.4", "The value '{2}' of attribute '{1}' on element '{0}' is not valid with respect to its fixed {value constraint}. The attribute must have a value of '{3}'.");
        template("cvc-complex-type.2.1", "Element '{0}' must have no character or element information item [children], because the type's content type is empty.");
        template("cvc-complex-type.2.2", "Element '{0}' must have no element [children], and the value must be valid.");
        template("cvc-complex-type.2.3", "Element '{0}' cannot have character [children], because the type's content type is element-only.");
        template("cvc-complex-type.2.4.a", "Invalid content was found starting with element '{0}'. One of '{1}' is expected.");
        template("cvc-complex-type.2.4.b", "The content of element '{0}' is not complete. One of '{1}' is expected.");
        template("cvc-complex-type.2.4.c", "The matching wildcard is strict, but no declaration can be found for element '{0}'.");
        template("cvc-complex-type.2.4.d", "Invalid content was found starting with element '{0}'. No child element is expected at this point.");
        template("cvc-complex-type.2.4.e", "'{0}' can occur a maximum of '{2}' times in the current sequence. This limit was exceeded. At this point one of '{1}' is expected.");
        template("cvc-complex-type.2.4.f", "'{0}' can occur a maximum of '{1}' times in the current sequence. This limit was exceeded. No child element is expected at this point.");
        template("cvc-complex-type.2.4.g", "Invalid content was found starting with element '{0}'. '{1}' is expected to occur a minimum of '{2}' times in the current sequence. One more instance is required to satisfy this constraint.");
        template("cvc-complex-type.2.4.h", "Invalid content was found starting with element '{0}'. '{1}' is expected to occur a minimum of '{2}' times in the current sequence. '{3}' more instances are required to satisfy this constraint.");
        template("cvc-complex-type.2.4.i", "The content of element '{0}' is not complete. '{1}' is expected to occur a minimum of '{2}' times. One more instance is required to satisfy this constraint.");
        template("cvc-complex-type.2.4.j", "The content of element '{0}' is not complete. '{1}' is expected to occur a minimum of '{2}' times. '{3}' more instances are required to satisfy this constraint.");
        template("cvc-complex-type.3.1", "Value '{2}' of attribute '{1}' of element '{0}' is not valid with respect to the corresponding attribute use. Attribute '{1}' has a fixed value of '{3}'.");
        template("cvc-complex-type.3.2.1", "Element '{0}' does not have an attribute wildcard for attribute '{1}'.");
        template("cvc-complex-type.3.2.2", "Attribute '{1}' is not allowed to appear in element '{0}'.");
        template("cvc-complex-type.4", "Attribute '{1}' must appear on element '{0}'.", "Attribute '{1}' belonging to namespace '{2}', must appear on element '{0}'.");
        template("cvc-datatype-valid.1.2.1", "'{0}' is not a valid value for '{1}'.");
        template("cvc-datatype-valid.1.2.2", "'{0}' is not a valid value of list type '{1}'.");
        template("cvc-datatype-valid.1.2.3", "'{0}' is not a valid value of union type '{1}'.");
        template("cvc-elt.1.a", "Cannot find the declaration of element '{0}'.");
        template("cvc-elt.1.b", "The name of the element does not match the name of the element declaration. Saw '{0}'. Expected '{1}'.");
        template("cvc-elt.3.1", "Attribute '{1}' must not appear on element '{0}', because the {nillable} property of '{0}' is false.");
        template("cvc-elt.3.2.1", "Element '{0}' cannot have character or element information [children], because '{1}' is specified.");
        template("cvc-elt.5.2.2.1", "Element '{0}' must have no element information item [children].");
        template("cvc-elt.5.2.2.2.1", "The value '{1}' of element '{0}' does not match the fixed {value constraint} value '{2}'.");
        template("cvc-elt.5.2.2.2.2", "The value '{1}' of element '{0}' does not match the {value constraint} value '{2}'.");
        template("cvc-enumeration-valid", "Value '{0}' is not facet-valid with respect to enumeration '{1}'. It must be a value from the enumeration.");
        template("cvc-fractionDigits-valid", "Value '{0}' has {1} fraction digits, but the number of fraction digits has been limited to {2}.");
        template("cvc-id.1", "There is no ID/IDREF binding for IDREF '{0}'.");
        template("cvc-id.2", "There are multiple occurrences of ID value '{0}'.");
        template("cvc-identity-constraint.4.1", "Duplicate unique value [{0}] declared for identity constraint \"{2}\" of element \"{1}\".");
        template("cvc-identity-constraint.4.2.2", "Duplicate key value [{0}] declared for identity constraint \"{2}\" of element \"{1}\".");
        TEMPLATES.put("cvc-identity-constraint.4.3", new Template[]{new Template("Key '{0}' with value '{1}' not found for identity constraint of element '{2}'.", 1)});
        template("cvc-length-valid", "Value '{0}' with length = '{1}' is not facet-valid with respect to length '{2}' for type '{3}'.");
        template("cvc-maxExclusive-valid", "Value '{0}' is not facet-valid with respect to maxExclusive '{1}' for type '{2}'.");
        template("cvc-maxInclusive-valid", "Value '{0}' is not facet-valid with respect to maxInclusive '{1}' for type '{2}'.");
        template("cvc-maxLength-valid", "Value '{0}' with length = '{1}' is not facet-valid with respect to maxLength '{2}' for type '{3}'.");
        template("cvc-minExclusive-valid", "Value '{0}' is not facet-valid with respect to minExclusive '{1}' for type '{2}'.");
        template("cvc-minInclusive-valid", "Value '{0}' is not facet-valid with respect to minInclusive '{1}' for type '{2}'.");
        template("cvc-minLength-valid", "Value '{0}' with length = '{1}' is not facet-valid with respect to minLength '{2}' for type '{3}'.");
        template("cvc-pattern-valid", "Value '{0}' is not facet-valid with respect to pattern '{1}' for type '{2}'.");
        template("cvc-totalDigits-valid", "Value '{0}' has {1} total digits, but the number of total digits has been limited to {2}.");
        template("cvc-type.3.1.1", "Element '{0}' is a simple type, so it cannot have attributes, excepting those whose namespace name is identical to 'http://www.w3.org/2001/XMLSchema-instance' and whose [local name] is one of 'type', 'nil', 'schemaLocation' or 'noNamespaceSchemaLocation'. However, the attribute, '{1}' was found.");
        template("cvc-type.3.1.2", "Element '{0}' is a simple type, so it must have no element information item [children].");
        template("cvc-type.3.1.3", "The value '{1}' of element '{0}' is not valid.");
        template("InvalidRegex", "Pattern value '{0}' is not a valid regular expression. The reported error was: '{1}'.");
        template("s4s-att-must-appear", "Attribute '{1}' must appear in element '{0}'.");
        template("s4s-att-not-allowed", "Attribute '{1}' cannot appear in element '{0}'.");
        template("s4s-elt-invalid", "Element '{0}' is not a valid element in a schema document.");
        template("s4s-elt-invalid-content.1", "The content of '{0}' is invalid.  Element '{1}' is invalid, misplaced, or occurs too often.");
        template("s4s-elt-schema-ns", "The namespace of element '{0}' must be from the schema namespace, 'http://www.w3.org/2001/XMLSchema'.");
        template("sch-props-correct.2", "A schema cannot contain two global components with the same name; this schema contains two occurrences of '{0}'.");
        template("schema_reference.4", "Failed to read schema document '{0}', because 1) could not find the document; 2) the document could not be read; 3) the root element of the document is not <xsd:schema>.");
        template("src-resolve", "Cannot resolve the name '{0}' to a(n) '{1}' component.");
        template("src-resolve.4.1", "Error resolving component '{2}'. It was detected that '{2}' has no namespace, but components with no target namespace are not referenceable from schema document '{0}'. If '{2}' is intended to have a namespace, perhaps a prefix needs to be provided. If it is intended that '{2}' has no namespace, then an 'import' without a \"namespace\" attribute should be added to '{0}'.");
        template("src-resolve.4.2", "Error resolving component '{2}'. It was detected that '{2}' is in namespace '{1}', but components from this namespace are not referenceable from schema document '{0}'. If this is the incorrect namespace, perhaps the prefix of '{2}' needs to be changed. If this is the correct namespace, then an appropriate 'import' tag should be added to '{0}'.");

        NOT_WELL_FORMED.put("XML document structures must start and end within the same entity.", "an element is not closed before the document ends");
        NOT_WELL_FORMED.put("Premature end of file.", "the document is empty or ends too early");
        NOT_WELL_FORMED.put("Content is not allowed in prolog.", "there is text before the root element");
        NOT_WELL_FORMED.put("Content is not allowed in trailing section.", "there is text after the root element");
        NOT_WELL_FORMED.put("The markup in the document following the root element must be well-formed.", "there is more than one root element");
    }

    private static void template(String code, String... messages) {
        Template[] templates = new Template[messages.length];
        for (int i = 0; i < messages.length; i++) {
            templates[i] = new Template(messages[i]);
        }
        TEMPLATES.put(code, templates);
    }

    private XmlSchemaProblems() {
    }

    /**
     * The problem for the error that stopped a validation, as validation stops at a document's first error.
     */
    static SchemaProblem firstError(Exception exception) {
        // without an error handler a fatal error looks like any other; the XML parser's fatal errors have no code
        if (exception instanceof SAXParseException && code(exception.getMessage()) != null && securityRestriction(exception.getMessage()) == null) {
            return problem((SAXParseException) exception, false);
        }
        return notWellFormed(exception, false);
    }

    /**
     * True when {@code report} holds an error that stopped the parser, so there are no more errors to list.
     */
    public static boolean stoppedTheParser(SchemaProblemReport report) {
        for (SchemaProblem problem : report.getProblems()) {
            if (problem.getKind() == Kind.NOT_XML || isRejectedForSecurity(problem)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True for a document the XML parser rejected for security, such as one that refers to an external DTD or passes
     * one of the JDK's XML processing limits, rather than for not being well-formed.
     */
    public static boolean isRejectedForSecurity(SchemaProblem problem) {
        String keyword = problem.getKeyword();
        return problem.getSchemaType() == SchemaProblem.SchemaType.XML_SCHEMA && keyword != null
            && (ACCESS_EXTERNAL_DTD.equals(keyword) || ACCESS_EXTERNAL_SCHEMA.equals(keyword) || keyword.startsWith(JDK_LIMIT_CODE));
    }

    /**
     * {@code first}, the report of a check that stopped at the first error, said to be only that.
     */
    public static SchemaProblemReport firstErrorOnly(SchemaProblemReport first) {
        return withHint(first, FIRST_ERROR_ONLY);
    }

    /**
     * {@code first}, for when listing every error was attempted but did not finish.
     */
    public static SchemaProblemReport notAllListed(SchemaProblemReport first) {
        return withHint(first, NOT_ALL_LISTED);
    }

    private static SchemaProblemReport withHint(SchemaProblemReport report, String hint) {
        if (report.getProblems().size() != 1 || stoppedTheParser(report)) {
            return report;
        }
        return SchemaProblemReport.of(report.getProblems().get(0).toBuilder().hint(hint).build());
    }

    /**
     * The problem for an XML Schema check that did not finish within {@code timeoutMillis}.
     */
    public static SchemaProblem timedOut(long timeoutMillis) {
        return SchemaProblem.problem(Kind.UNDECIDED, "the schema cannot be checked, because the check did not finish within regexMatchingTimeoutMillis (" + timeoutMillis + " ms), " + NEVER_MATCHES)
            .schemaType(SchemaProblem.SchemaType.XML_SCHEMA)
            .hint("simplify the schema's patterns, or raise mockserver.regexMatchingTimeoutMillis")
            .build();
    }

    /**
     * The problem for an XML Schema check that failed without deciding, because of {@code throwable}.
     */
    public static SchemaProblem undecided(Throwable throwable) {
        return SchemaProblems.undecided(throwable).toBuilder().schemaType(SchemaProblem.SchemaType.XML_SCHEMA).build();
    }

    /**
     * @param stop true once the caller no longer wants the errors; asked, with the thread's interrupt status, at each
     *             error and each block of the document read
     */
    static Collector documentErrors(BooleanSupplier stop) {
        return new Collector(false, stop);
    }

    static Collector schemaErrors() {
        return new Collector(true, () -> false);
    }

    /**
     * Collects a validation's errors as problems: the first {@link SchemaProblemReport#MAX_PROBLEMS_SHOWN} distinct
     * ones, and a count of the rest, stopping the validation at {@link #MAX_ERRORS_COUNTED}. An error Xerces reports
     * twice, once for the value and once for the element or attribute holding it, is one problem located at that
     * element or attribute.
     */
    static final class Collector implements ErrorHandler {
        private final boolean schemaDocument;
        private final BooleanSupplier stop;
        private final Map<String, SchemaProblem> problems = new LinkedHashMap<>();
        // the lines of the problems counted but not kept, so one repeated is counted once
        private final Set<String> notShownLines = new HashSet<>();
        private long notShown;
        private int errorsRead;
        private boolean fatal;
        private boolean full;
        private boolean cancelled;
        private SAXParseException firstException;
        private String lastCode;
        private int lastLine;
        private int lastColumn;
        private String lastKey;

        private Collector(boolean schemaDocument, BooleanSupplier stop) {
            this.schemaDocument = schemaDocument;
            this.stop = stop;
        }

        @Override
        public void warning(SAXParseException exception) {
            // ignored, as the validator ignores warnings when it has no error handler
        }

        @Override
        public void error(SAXParseException exception) throws SAXException {
            add(exception, false);
            if (problems.size() + notShown >= MAX_ERRORS_COUNTED || ++errorsRead >= MAX_ERRORS_READ) {
                full = true;
                throw new SAXException("stopped after " + MAX_ERRORS_COUNTED + " errors");
            }
            if (isCancelled()) {
                throw new SAXException("stopped, because the caller no longer wants the errors");
            }
        }

        /**
         * True, from the first time it is asked after the caller stopped wanting the errors; never for a schema.
         */
        boolean isCancelled() {
            if (!cancelled && !schemaDocument && (Thread.currentThread().isInterrupted() || stop.getAsBoolean())) {
                cancelled = true;
            }
            return cancelled;
        }

        /**
         * True when the validation stopped because {@link #isCancelled()}.
         */
        boolean wasCancelled() {
            return cancelled;
        }

        /**
         * {@code document}, read so that the validation stops at the next block once {@link #isCancelled()}, even
         * when the document has no more errors.
         */
        InputStream watch(InputStream document) {
            return new FilterInputStream(document) {
                @Override
                public int read() throws IOException {
                    stopIfCancelled();
                    return super.read();
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    stopIfCancelled();
                    return super.read(buffer, offset, length);
                }
            };
        }

        private void stopIfCancelled() throws InterruptedIOException {
            if (isCancelled()) {
                throw new InterruptedIOException("stopped, because the caller no longer wants the errors");
            }
        }

        @Override
        public void fatalError(SAXParseException exception) throws SAXException {
            add(exception, true);
            fatal = true;
            throw exception;
        }

        /**
         * Records why the validation stopped, unless it was an error already reported to this handler.
         */
        void stoppedBy(Exception exception) {
            if (!fatal && !full && !cancelled) {
                if (firstException == null && exception instanceof SAXParseException) {
                    firstException = (SAXParseException) exception;
                }
                keep(notWellFormed(exception, schemaDocument));
            }
        }

        boolean found() {
            return !problems.isEmpty() || notShown > 0;
        }

        SAXParseException firstException() {
            return firstException;
        }

        SchemaProblemReport report() {
            SchemaProblemReport report = SchemaProblemReport.of(new ArrayList<>(problems.values()), notShown, 0);
            return full ? report.stoppedEarly() : report;
        }

        private void add(SAXParseException exception, boolean fatalError) {
            if (firstException == null) {
                firstException = exception;
            }
            String code = fatalError ? null : code(exception.getMessage());
            int line = exception.getLineNumber();
            int column = exception.getColumnNumber();
            boolean samePlace = lastCode != null && line == lastLine && column == lastColumn;
            if (code != null && samePlace && isFollowUp(lastCode, code)) {
                if (lastKey != null) {
                    SchemaProblem merged = mergeFollowUp(problems.get(lastKey), exception, code);
                    if (merged != null) {
                        problems.remove(lastKey);
                        lastKey = keep(merged);
                    }
                }
                return;
            }
            lastCode = code == null ? "" : code;
            lastLine = line;
            lastColumn = column;
            SchemaProblem problem = fatalError ? notWellFormed(exception, schemaDocument) : problem(exception, schemaDocument);
            lastKey = keep(problem);
        }

        /**
         * Keeps {@code problem} while there is room, once however often it repeats, and otherwise counts it; returns
         * the key it is kept under, or null when it was only counted.
         */
        private String keep(SchemaProblem problem) {
            String line = problem.line();
            if (problems.containsKey(line)) {
                return line;
            }
            if (problems.size() < SchemaProblemReport.MAX_PROBLEMS_SHOWN) {
                problems.put(line, problem);
                return line;
            }
            if (notShownLines.add(line)) {
                notShown++;
            }
            return null;
        }
    }

    /**
     * True when Xerces reports {@code code} at the same place as {@code previous} only to restate it.
     */
    private static boolean isFollowUp(String previous, String code) {
        switch (code) {
            case "cvc-type.3.1.3":
                return isValueCheck(previous);
            case "cvc-attribute.3":
                return isValueCheck(previous) || "cvc-id.2".equals(previous);
            case "src-resolve":
                return previous.startsWith("src-resolve.4");
            case "s4s-elt-invalid":
            case "schema_reference.4":
                return "s4s-elt-schema-ns".equals(previous) || "s4s-elt-invalid".equals(previous);
            default:
                return false;
        }
    }

    private static boolean isValueCheck(String code) {
        return code.startsWith("cvc-datatype-valid") || (code.startsWith("cvc-") && code.endsWith("-valid"));
    }

    /**
     * {@code previous} given the element or attribute that {@code followUp} names, or replaced by it; null to keep
     * {@code previous} as it is.
     */
    private static SchemaProblem mergeFollowUp(SchemaProblem previous, SAXParseException followUp, String code) {
        String[] arguments = arguments(code, rest(followUp.getMessage(), code));
        if (arguments == null) {
            return null;
        }
        switch (code) {
            case "cvc-type.3.1.3":
                return previous.toBuilder().location(previous.getLocation() + ", " + element(arguments[0])).build();
            case "cvc-attribute.3":
                return previous.toBuilder().location(previous.getLocation() + ", " + attribute(arguments[1], arguments[0])).build();
            default:
                // a src-resolve after src-resolve.4.x is kept as the more specific 4.x; Xerces does not always send it
                return null;
        }
    }

    private static SchemaProblem notWellFormed(Exception exception, boolean schemaDocument) {
        String message = exception.getMessage();
        String where = "";
        if (exception instanceof SAXParseException && ((SAXParseException) exception).getLineNumber() > 0) {
            where = " at line " + ((SAXParseException) exception).getLineNumber() + ", column " + ((SAXParseException) exception).getColumnNumber();
        }
        String restriction = securityRestriction(message);
        if (restriction != null) {
            return SchemaProblem.problem(schemaDocument ? Kind.SCHEMA_INVALID : Kind.OTHER, "XML rejected for security" + where + ": " + securityReason(restriction, message))
                .schemaType(SchemaProblem.SchemaType.XML_SCHEMA)
                .keyword(restriction)
                .build();
        }
        String shown = message == null || message.isBlank() ? exception.getClass().getSimpleName() : escapeControlCharactersForLog(shorten(message, MAX_MESSAGE_CHARACTERS));
        if (exception instanceof UnsupportedEncodingException) {
            // its message is the encoding the document declares
            String encoding = found(String.valueOf(message));
            return SchemaProblem.problem(schemaDocument ? Kind.SCHEMA_INVALID : Kind.NOT_XML, "cannot read the XML, because the encoding it declares, " + encoding + ", is not supported")
                .schemaType(SchemaProblem.SchemaType.XML_SCHEMA)
                .keyword(UNSUPPORTED_ENCODING)
                .found(encoding)
                .build();
        }
        if (!(exception instanceof SAXException)) {
            return SchemaProblem.problem(schemaDocument ? Kind.SCHEMA_INVALID : Kind.NOT_XML, "cannot read the XML: " + shown)
                .schemaType(SchemaProblem.SchemaType.XML_SCHEMA)
                .build();
        }
        String reason = message == null || message.isBlank() ? shown : NOT_WELL_FORMED.getOrDefault(message, shown);
        return SchemaProblem.problem(schemaDocument ? Kind.SCHEMA_INVALID : Kind.NOT_XML, "not well-formed XML" + where + ": " + reason)
            .schemaType(SchemaProblem.SchemaType.XML_SCHEMA)
            .build();
    }

    /**
     * True for a document whose declared encoding the JDK cannot read.
     */
    public static boolean isUnsupportedEncoding(SchemaProblem problem) {
        return problem.getSchemaType() == SchemaProblem.SchemaType.XML_SCHEMA && UNSUPPORTED_ENCODING.equals(problem.getKeyword());
    }

    /**
     * The restriction a JDK XML parser message says it enforced: the {@code accessExternal*} property it names at its
     * end, or the {@code JAXP*} code of a processing limit it starts with; null for any other message.
     */
    private static String securityRestriction(String message) {
        if (message == null) {
            return null;
        }
        if (message.endsWith("restriction set by the " + ACCESS_EXTERNAL_DTD + " property.")) {
            return ACCESS_EXTERNAL_DTD;
        }
        if (message.endsWith("restriction set by the " + ACCESS_EXTERNAL_SCHEMA + " property.")) {
            return ACCESS_EXTERNAL_SCHEMA;
        }
        String code = code(message);
        return code != null && code.startsWith(JDK_LIMIT_CODE) ? code : null;
    }

    private static String securityReason(String restriction, String message) {
        switch (restriction) {
            case ACCESS_EXTERNAL_DTD:
                return "it refers to an external DTD, which MockServer does not read (" + ACCESS_EXTERNAL_DTD + ")";
            case ACCESS_EXTERNAL_SCHEMA:
                return "it refers to an external schema, which MockServer does not read (" + ACCESS_EXTERNAL_SCHEMA + ")";
            default:
                return "it passes a limit the JDK's XML parser sets for security, " + escapeControlCharactersForLog(shorten(message, MAX_MESSAGE_CHARACTERS));
        }
    }

    private static SchemaProblem problem(SAXParseException exception, boolean schemaDocument) {
        String message = exception.getMessage() == null ? "" : exception.getMessage();
        String code = code(message);
        String rest = code == null ? message : rest(message, code);
        Wording wording = code == null ? null : wording(code, arguments(code, rest));
        if (wording == null) {
            wording = new Wording(Kind.OTHER, null, escapeControlCharactersForLog(shorten(rest, MAX_MESSAGE_CHARACTERS)));
        }
        String location = position(exception);
        if (wording.subject != null) {
            location = location == null ? wording.subject : location + ", " + wording.subject;
        }
        return SchemaProblem.problem(schemaDocument ? Kind.SCHEMA_INVALID : wording.kind, code == null ? wording.message : wording.message + " (" + code + ")")
            .schemaType(SchemaProblem.SchemaType.XML_SCHEMA)
            .keyword(code)
            .location(location)
            .expected(wording.expected)
            .found(wording.found)
            .build();
    }

    private static String position(SAXParseException exception) {
        return exception.getLineNumber() > 0 ? "line " + exception.getLineNumber() + ", column " + exception.getColumnNumber() : null;
    }

    /**
     * The code a Xerces message starts with, such as {@code cvc-complex-type.2.4.a}, or null.
     */
    static String code(String message) {
        if (message == null) {
            return null;
        }
        int colon = message.indexOf(": ");
        if (colon <= 0 || colon > 64) {
            return null;
        }
        for (int i = 0; i < colon; i++) {
            char c = message.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '-' || c == '.' || c == '_')) {
                return null;
            }
        }
        return message.substring(0, colon);
    }

    private static String rest(String message, String code) {
        return message.substring(code.length() + 2);
    }

    private static String[] arguments(String code, String rest) {
        Template[] templates = TEMPLATES.get(code);
        if (templates != null) {
            for (Template template : templates) {
                String[] arguments = template.match(rest);
                if (arguments != null) {
                    return arguments;
                }
            }
        }
        return null;
    }

    private static Wording wording(String code, String[] a) {
        if (a == null) {
            return null;
        }
        switch (code) {
            case "cvc-datatype-valid.1.2.1":
                return new Wording(Kind.TYPE, null, "expected " + ofType(a[1], "a value of type ", "a valid value"), a[1], found(a[0]));
            case "cvc-datatype-valid.1.2.2":
                return new Wording(Kind.TYPE, null, "expected " + ofType(a[1], "a list of type ", "a valid list"), a[1], found(a[0]));
            case "cvc-datatype-valid.1.2.3":
                return new Wording(Kind.TYPE, null, "expected " + ofType(a[1], "a value of the union type ", "a valid value of its union type"), a[1], found(a[0]));
            case "cvc-type.3.1.3":
                return new Wording(Kind.OTHER, element(a[0]), "value " + found(a[1]) + " is not valid");
            case "cvc-attribute.3":
                return new Wording(Kind.TYPE, attribute(a[1], a[0]), "expected " + ofType(a[3], "a value of type ", "a valid value"), a[3], found(a[2]));
            case "cvc-attribute.4":
            case "cvc-complex-type.3.1":
                return new Wording(Kind.CONST, attribute(a[1], a[0]), "expected the fixed value " + schemaValue(a[3]), a[3], found(a[2]));
            case "cvc-complex-type.2.1":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "must be empty");
            case "cvc-complex-type.2.2":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "must not have child elements");
            case "cvc-complex-type.2.3":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "must not contain text, only child elements");
            case "cvc-complex-type.2.4.a":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "unexpected element, expected " + elements(a[1]));
            case "cvc-complex-type.2.4.b":
                return new Wording(Kind.REQUIRED, element(a[0]), "is missing a child element, expected " + elements(a[1]));
            case "cvc-complex-type.2.4.c":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "unexpected element, it is not declared and the schema's wildcard is strict");
            case "cvc-complex-type.2.4.d":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "unexpected element, no more child elements are allowed here");
            case "cvc-complex-type.2.4.e":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "occurs more than " + times(a[2]) + ", expected " + elements(a[1]));
            case "cvc-complex-type.2.4.f":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "occurs more than " + times(a[1]));
            case "cvc-complex-type.2.4.g":
            case "cvc-complex-type.2.4.h":
                return new Wording(Kind.REQUIRED, element(a[0]), "unexpected element, " + element(a[1]) + " must occur at least " + times(a[2]) + " before it");
            case "cvc-complex-type.2.4.i":
            case "cvc-complex-type.2.4.j":
                return new Wording(Kind.REQUIRED, element(a[0]), "is missing a child element, " + element(a[1]) + " must occur at least " + times(a[2]));
            case "cvc-complex-type.3.2.1":
            case "cvc-complex-type.3.2.2":
                return new Wording(Kind.NOT_ALLOWED, attribute(a[1], a[0]), "attribute is not allowed");
            case "cvc-complex-type.4":
                return new Wording(Kind.REQUIRED, element(a[0]), "required attribute " + name(a[1]) + " is missing");
            case "cvc-elt.1.a":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "element is not declared in the schema");
            case "cvc-elt.1.b":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "unexpected element, expected " + element(a[1]));
            case "cvc-elt.3.1":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "must not be nil, its declaration is not nillable");
            case "cvc-elt.3.2.1":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "is nil, so it must be empty");
            case "cvc-elt.5.2.2.1":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "must not have child elements, it has a fixed value");
            case "cvc-elt.5.2.2.2.1":
            case "cvc-elt.5.2.2.2.2":
                return new Wording(Kind.CONST, element(a[0]), "expected the fixed value " + schemaValue(a[2]), a[2], found(a[1]));
            case "cvc-enumeration-valid":
                String allowed = values(a[1]);
                return new Wording(Kind.ENUM, null, "expected one of " + allowed, allowed, found(a[0]));
            case "cvc-pattern-valid":
                String pattern = escapeControlCharactersForLog(shorten(a[1], MAX_VALUE_CHARACTERS));
                return new Wording(Kind.PATTERN, null, "does not match the pattern " + pattern, pattern, found(a[0]));
            case "cvc-length-valid":
                return new Wording(Kind.LENGTH, null, "must have a length of " + number(a[2]) + ", found " + number(a[1]));
            case "cvc-minLength-valid":
                return new Wording(Kind.LENGTH, null, "must have a length of at least " + number(a[2]) + ", found " + number(a[1]));
            case "cvc-maxLength-valid":
                return new Wording(Kind.LENGTH, null, "must have a length of at most " + number(a[2]) + ", found " + number(a[1]));
            case "cvc-minInclusive-valid":
                return new Wording(Kind.RANGE, null, "must be at least " + number(a[1]), a[1], number(a[0]));
            case "cvc-maxInclusive-valid":
                return new Wording(Kind.RANGE, null, "must be at most " + number(a[1]), a[1], number(a[0]));
            case "cvc-minExclusive-valid":
                return new Wording(Kind.RANGE, null, "must be greater than " + number(a[1]), a[1], number(a[0]));
            case "cvc-maxExclusive-valid":
                return new Wording(Kind.RANGE, null, "must be less than " + number(a[1]), a[1], number(a[0]));
            case "cvc-totalDigits-valid":
                return new Wording(Kind.RANGE, null, "must have at most " + digits(a[2]) + ", found " + number(a[1]));
            case "cvc-fractionDigits-valid":
                return new Wording(Kind.RANGE, null, "must have at most " + digits(a[2]) + " after the decimal point, found " + number(a[1]));
            case "cvc-id.1":
                return new Wording(Kind.OTHER, null, "IDREF " + found(a[0]) + " does not match any ID in the document");
            case "cvc-id.2":
                return new Wording(Kind.OTHER, null, "ID " + found(a[0]) + " is used more than once");
            case "cvc-identity-constraint.4.1":
            case "cvc-identity-constraint.4.2.2":
                return new Wording(Kind.OTHER, element(a[1]), "the value [" + escapeControlCharactersForLog(shorten(a[0], MAX_VALUE_CHARACTERS)) + "] is repeated, but " + schemaValue(a[2]) + " requires it to be unique");
            case "cvc-identity-constraint.4.3":
                return new Wording(Kind.OTHER, element(a[2]), "no key " + schemaValue(a[0]) + " has the value " + found(a[1]));
            case "cvc-type.3.1.1":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "has a simple type, so it cannot have the attribute " + name(a[1]));
            case "cvc-type.3.1.2":
                return new Wording(Kind.NOT_ALLOWED, element(a[0]), "has a simple type, so it cannot have child elements");
            case "src-resolve":
                return new Wording(Kind.SCHEMA_INVALID, null, "cannot find the " + name(a[1]) + " " + schemaValue(a[0]));
            case "src-resolve.4.1":
                return new Wording(Kind.SCHEMA_INVALID, null, schemaValue(a[2]) + " has no namespace, and this schema cannot refer to components without one unless it imports them");
            case "src-resolve.4.2":
                return new Wording(Kind.SCHEMA_INVALID, null, XMLConstants.W3C_XML_SCHEMA_NS_URI.equals(a[1])
                    ? "cannot find " + schemaValue(a[2]) + ", the XML Schema namespace has nothing of that name"
                    : "cannot find " + schemaValue(a[2]) + " in the namespace " + name(a[1]) + ", which this schema does not import");
            case "InvalidRegex":
                return new Wording(Kind.SCHEMA_INVALID, null, "the pattern " + schemaValue(a[0]) + " is not a valid regular expression: " + sentence(a[1]));
            case "s4s-att-must-appear":
                return new Wording(Kind.SCHEMA_INVALID, null, "<xs:" + name(a[0]) + "> is missing its required attribute " + name(a[1]));
            case "s4s-att-not-allowed":
                return new Wording(Kind.SCHEMA_INVALID, null, "<xs:" + name(a[0]) + "> cannot have the attribute " + name(a[1]));
            case "s4s-elt-invalid":
                return new Wording(Kind.SCHEMA_INVALID, null, element(a[0]) + " is not an XML Schema element");
            case "s4s-elt-invalid-content.1":
                return new Wording(Kind.SCHEMA_INVALID, null, "<xs:" + name(a[1]) + "> is not allowed in <xs:" + name(a[0]) + ">: it is unknown, misplaced or repeated");
            case "s4s-elt-schema-ns":
                return new Wording(Kind.SCHEMA_INVALID, null, element(a[0]) + " is not in the XML Schema namespace http://www.w3.org/2001/XMLSchema");
            case "sch-props-correct.2":
                return new Wording(Kind.SCHEMA_INVALID, null, "two global components are named " + schemaValue(localName(a[0])));
            case "schema_reference.4":
                return new Wording(Kind.SCHEMA_INVALID, null, "cannot read the schema document " + schemaValue(a[0]));
            default:
                return null;
        }
    }

    // Xerces names a type the schema did not name #AnonType_..., which means nothing to the reader
    private static String ofType(String type, String named, String anonymous) {
        return type.startsWith("#") ? anonymous : named + name(type);
    }

    private static String element(String name) {
        return "<" + name(name) + ">";
    }

    private static String attribute(String attribute, String element) {
        String name = attribute.startsWith(XSI_NAMESPACE_PREFIX) ? "xsi:" + attribute.substring(XSI_NAMESPACE_PREFIX.length()) : attribute;
        return "attribute " + name(name) + " of " + element(element);
    }

    private static String name(String name) {
        return escapeControlCharactersForLog(shorten(name, MAX_VALUE_CHARACTERS));
    }

    private static String found(String value) {
        return SchemaProblems.showString(value, SchemaProblems.SHOW_VALUES);
    }

    private static String schemaValue(String value) {
        return SchemaProblems.quote(shorten(value, MAX_VALUE_CHARACTERS));
    }

    private static String number(String value) {
        return value.length() > MAX_VALUE_CHARACTERS ? "a value of " + value.length() + " characters" : escapeControlCharactersForLog(value);
    }

    private static String times(String count) {
        return "1".equals(count) ? "once" : number(count) + " times";
    }

    private static String digits(String count) {
        return number(count) + ("1".equals(count) ? " digit" : " digits");
    }

    private static String localName(String name) {
        return name.substring(name.lastIndexOf(',') + 1);
    }

    private static String sentence(String text) {
        String trimmed = text.endsWith(".") ? text.substring(0, text.length() - 1) : text;
        if (!trimmed.isEmpty()) {
            trimmed = trimmed.substring(0, 1).toLowerCase(Locale.ROOT) + trimmed.substring(1);
        }
        return escapeControlCharactersForLog(shorten(trimmed, MAX_MESSAGE_CHARACTERS));
    }

    /**
     * Xerces' list of expected elements, such as {@code {a, "urn:x":b, WC[##any]}}, as {@code one of <a>, <{urn:x}b>, any element}.
     */
    private static String elements(String list) {
        String[] names = split(list, '{', '}');
        StringBuilder shown = new StringBuilder(names.length > 1 ? "one of " : "");
        for (int i = 0; i < names.length && i < MAX_ENUM_VALUES; i++) {
            if (i > 0) {
                shown.append(", ");
            }
            String name = names[i];
            if (name.startsWith("WC[")) {
                shown.append("any element");
            } else if (name.startsWith("\"") && name.indexOf("\":", 1) > 0) {
                int end = name.indexOf("\":", 1);
                shown.append("<{").append(name(name.substring(1, end))).append('}').append(name(name.substring(end + 2))).append('>');
            } else {
                shown.append(element(name));
            }
        }
        if (names.length > MAX_ENUM_VALUES) {
            shown.append(" and ").append(names.length - MAX_ENUM_VALUES).append(" more");
        }
        return shown.toString();
    }

    /**
     * Xerces' list of allowed values, such as {@code [NEW, DONE]}, quoted; a value that itself holds ", " is split.
     */
    private static String values(String list) {
        String[] values = split(list, '[', ']');
        StringBuilder shown = new StringBuilder();
        for (int i = 0; i < values.length && i < MAX_ENUM_VALUES; i++) {
            if (i > 0) {
                shown.append(", ");
            }
            shown.append(schemaValue(values[i]));
        }
        if (values.length > MAX_ENUM_VALUES) {
            shown.append(" and ").append(values.length - MAX_ENUM_VALUES).append(" more");
        }
        return shown.toString();
    }

    private static String[] split(String list, char open, char close) {
        String inner = list.length() >= 2 && list.charAt(0) == open && list.charAt(list.length() - 1) == close ? list.substring(1, list.length() - 1) : list;
        return inner.split(", ", -1);
    }

    private static final class Wording {
        private final Kind kind;
        private final String subject;
        private final String message;
        private final String expected;
        private final String found;

        private Wording(Kind kind, String subject, String message) {
            this(kind, subject, message, null, null);
        }

        private Wording(Kind kind, String subject, String message, String expected, String found) {
            this.kind = kind;
            this.subject = subject;
            this.message = found == null ? message : message + ", found " + found;
            this.expected = expected;
            this.found = found;
        }
    }

    /**
     * A message template with numbered placeholders, such as {@code Value '{0}' is not valid for '{1}'.}, read by
     * finding its fixed text in order, so reading it takes time linear in the message.
     */
    static final class Template {
        private final String[] literals;
        private final int[] placeholders;
        private final int arguments;
        private final int documentValue;

        Template(String pattern) {
            this(pattern, 0);
        }

        /**
         * {@code documentValue} is the position, among the placeholders as they appear, of the one that holds the
         * document's own text; every other placeholder holds a name, which cannot contain the fixed text.
         */
        Template(String pattern, int documentValue) {
            this.documentValue = documentValue;
            List<String> literals = new ArrayList<>();
            List<Integer> placeholders = new ArrayList<>();
            int max = -1;
            StringBuilder literal = new StringBuilder();
            for (int i = 0; i < pattern.length(); i++) {
                char c = pattern.charAt(i);
                if (c == '{' && i + 2 < pattern.length() && Character.isDigit(pattern.charAt(i + 1)) && pattern.charAt(i + 2) == '}') {
                    int index = pattern.charAt(i + 1) - '0';
                    literals.add(literal.toString());
                    literal.setLength(0);
                    placeholders.add(index);
                    max = Math.max(max, index);
                    i += 2;
                } else {
                    literal.append(c);
                }
            }
            literals.add(literal.toString());
            this.literals = literals.toArray(new String[0]);
            this.placeholders = placeholders.stream().mapToInt(Integer::intValue).toArray();
            this.arguments = max + 1;
        }

        /**
         * The placeholders' values in {@code text}, by number, or null when {@code text} does not fit. The document's
         * value may contain the fixed text around it, so the names before it are read from the start and the names
         * after it from the end, each scan once over its part of the message.
         */
        String[] match(String text) {
            String prefix = literals[0];
            String suffix = literals[literals.length - 1];
            if (!text.startsWith(prefix) || !text.endsWith(suffix) || text.length() < prefix.length() + (placeholders.length == 0 ? 0 : suffix.length())) {
                return null;
            }
            if (placeholders.length == 0) {
                return text.length() == prefix.length() ? new String[0] : null;
            }
            String[] values = new String[arguments];
            int start = prefix.length();
            for (int i = 0; i < documentValue; i++) {
                String after = literals[i + 1];
                int found = text.indexOf(after, start);
                if (found < 0) {
                    return null;
                }
                values[placeholders[i]] = text.substring(start, found);
                start = found + after.length();
            }
            int end = text.length() - suffix.length();
            if (end < start) {
                return null;
            }
            for (int i = placeholders.length - 1; i > documentValue; i--) {
                String before = literals[i];
                int found = text.lastIndexOf(before, end - before.length());
                if (found < start) {
                    return null;
                }
                values[placeholders[i]] = text.substring(found + before.length(), end);
                end = found;
            }
            values[placeholders[documentValue]] = text.substring(start, end);
            return values;
        }
    }
}
