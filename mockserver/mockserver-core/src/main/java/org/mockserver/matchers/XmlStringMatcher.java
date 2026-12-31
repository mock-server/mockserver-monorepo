package org.mockserver.matchers;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.apache.commons.lang3.StringUtils;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.NottableString;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.xml.sax.SAXException;
import org.xmlunit.ConfigurationException;
import org.xmlunit.XMLUnitException;
import org.xmlunit.builder.DiffBuilder;
import org.xmlunit.builder.Input;
import org.xmlunit.diff.DefaultNodeMatcher;
import org.xmlunit.diff.Diff;
import org.xmlunit.diff.DifferenceEvaluators;
import org.xmlunit.diff.ElementSelectors;
import org.xmlunit.input.CommentLessSource;
import org.xmlunit.input.WhitespaceNormalizedSource;
import org.xmlunit.input.WhitespaceStrippedSource;
import org.xmlunit.placeholder.PlaceholderDifferenceEvaluator;
import org.xmlunit.util.DocumentBuilderFactoryConfigurer;
import org.xmlunit.util.TransformerFactoryConfigurer;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import javax.xml.transform.Source;
import javax.xml.transform.Templates;
import javax.xml.transform.TransformerConfigurationException;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMResult;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamSource;
import java.io.IOException;
import java.io.StringReader;

import static org.mockserver.model.NottableString.string;

/**
 * @author jamesdbloom
 */
public class XmlStringMatcher extends BodyMatcher<String> {
    private static final String[] EXCLUDED_FIELDS = {"mockServerLogger"};
    /**
     * XMLUnit compares and strips whitespace recursively, so a document nested deeper than this would
     * overflow the stack of the thread matching it. Rejecting it while parsing makes it a plain non-match.
     * The XML-to-JSON conversion for JSON matchers applies the same limit.
     */
    public static final int MAX_ELEMENT_DEPTH = 256;
    // XMLUnit's own hardening plus the depth limit; namespace aware up front so XMLUnit never toggles it
    // on this shared factory. Null when the parser rejects the limit, in which case XMLUnit's default is used.
    static final DocumentBuilderFactory DOCUMENT_BUILDER_FACTORY = depthLimitedDocumentBuilderFactory();
    // Built once because XMLInputFactory.newInstance() runs the provider lookup on every call. Readers
    // are created under its lock, because JAXP does not promise a factory is safe to share.
    // Null when the parser rejects the hardening, in which case every check builds a factory as before.
    private static final XMLInputFactory DEPTH_CHECK_INPUT_FACTORY = sharedDepthCheckInputFactory();
    // XMLUnit's ignoreComments() compiles its comment-stripping stylesheet on every match. Templates are
    // thread-safe, so the same stylesheet, on a factory configured as XMLUnit configures it, is compiled
    // once. Null when it does not compile, in which case matching uses XMLUnit's own pipeline.
    private static final Templates COMMENT_STRIPPING_TEMPLATES = commentStrippingTemplates();
    private final MockServerLogger mockServerLogger;
    private NottableString matcher = string("THIS SHOULD NEVER MATCH");
    private boolean validMatcher;

    XmlStringMatcher(MockServerLogger mockServerLogger, final String matcher) {
        this(mockServerLogger, string(matcher));
    }

    XmlStringMatcher(MockServerLogger mockServerLogger, final NottableString matcher) {
        this.mockServerLogger = mockServerLogger;
        try {
            this.matcher = matcher;
            Input.fromString(this.matcher.getValue()).build();
            this.validMatcher = true;
            warnIfMatcherTooDeep();
        } catch (Exception e) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("error while creating xml string matcher for [" + matcher + "]" + e.getMessage())
                    .setThrowable(e)
            );
        }
    }

    private void warnIfMatcherTooDeep() {
        if (DOCUMENT_BUILDER_FACTORY != null && mockServerLogger != null && exceedsMaxElementDepth(matcher.getValue())) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.WARN)
                    .setMessageFormat("xml body matcher is nested more than {} elements deep, so it can never match:{}")
                    .setArguments(MAX_ELEMENT_DEPTH, matcher)
            );
        }
    }

    static boolean exceedsMaxElementDepth(String xml) {
        if (xml == null) {
            return false;
        }
        XMLStreamReader reader = null;
        try {
            XMLInputFactory inputFactory = DEPTH_CHECK_INPUT_FACTORY != null ? DEPTH_CHECK_INPUT_FACTORY : newDepthCheckInputFactory();
            synchronized (inputFactory) {
                reader = inputFactory.createXMLStreamReader(new StringReader(xml));
            }
            int depth = 0;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT && ++depth > MAX_ELEMENT_DEPTH) {
                    return true;
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    depth--;
                }
            }
            return false;
        } catch (Exception exception) {
            return false;
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Exception ignore) {
                    // nothing to release
                }
            }
        }
    }

    private static XMLInputFactory newDepthCheckInputFactory() {
        XMLInputFactory inputFactory = XMLInputFactory.newInstance();
        inputFactory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        inputFactory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return inputFactory;
    }

    private static XMLInputFactory sharedDepthCheckInputFactory() {
        try {
            return newDepthCheckInputFactory();
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static Templates commentStrippingTemplates() {
        try {
            return TransformerFactoryConfigurer.Default.configure(TransformerFactory.newInstance())
                .newTemplates(new StreamSource(new StringReader(CommentLessSource.STYLE)));
        } catch (Throwable throwable) {
            LoggerFactory.getLogger(XmlStringMatcher.class).warn("xml body matching will compile its comment-stripping stylesheet on every match,"
                + " because it could not be compiled once", throwable);
            return null;
        }
    }

    private static DocumentBuilderFactory depthLimitedDocumentBuilderFactory() {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactoryConfigurer.builder()
                .withDTDParsingDisabled()
                .withDTDLoadingDisabled()
                .withXIncludeAware(false)
                .withExpandEntityReferences(false)
                .withAttribute("jdk.xml.maxElementDepth", String.valueOf(MAX_ELEMENT_DEPTH))
                .build()
                .configure(DocumentBuilderFactory.newInstance());
            factory.setNamespaceAware(true);
            return factory;
        } catch (Throwable throwable) {
            LoggerFactory.getLogger(XmlStringMatcher.class).warn("xml body matching has no element depth limit, because the xml parser rejected"
                + " jdk.xml.maxElementDepth, so a deeply nested body can overflow the stack while it is compared", throwable);
            return null;
        }
    }

    Diff diff(String matched) {
        if (COMMENT_STRIPPING_TEMPLATES == null) {
            return configure(DiffBuilder.compare(Input.fromString(this.matcher.getValue()))
                .ignoreComments()
                .ignoreWhitespace()
                .normalizeWhitespace())
                .withTest(Input.fromString(matched))
                .build();
        }
        // both inputs are read before either is parsed, as DiffBuilder does, so a failure reports the same cause
        Source controlInput = Input.fromString(this.matcher.getValue()).build();
        Source testInput = Input.fromString(matched).build();
        Source control = withoutWhitespaceOrComments(controlInput);
        Source test = withoutWhitespaceOrComments(testInput);
        return configure(DiffBuilder.compare(control)).withTest(test).build();
    }

    private static DiffBuilder configure(DiffBuilder diffBuilder) {
        if (DOCUMENT_BUILDER_FACTORY != null) {
            diffBuilder = diffBuilder.withDocumentBuilderFactory(DOCUMENT_BUILDER_FACTORY);
        }
        return diffBuilder
            .checkForSimilar()
            .withNodeMatcher(new DefaultNodeMatcher(ElementSelectors.byName))
            .withDifferenceEvaluator(DifferenceEvaluators.chain(new PlaceholderDifferenceEvaluator(), DifferenceEvaluators.Default));
    }

    // The same steps, in the same order, as DiffBuilder's ignoreWhitespace(), normalizeWhitespace() and
    // ignoreComments(); the order matters, because stripping comments can join two text nodes.
    private static Source withoutWhitespaceOrComments(Source source) {
        Source stripped = DOCUMENT_BUILDER_FACTORY != null
            ? new WhitespaceStrippedSource(source, DOCUMENT_BUILDER_FACTORY)
            : new WhitespaceStrippedSource(source);
        Source normalized = DOCUMENT_BUILDER_FACTORY != null
            ? new WhitespaceNormalizedSource(stripped, DOCUMENT_BUILDER_FACTORY)
            : new WhitespaceNormalizedSource(stripped);
        try {
            DOMResult result = new DOMResult();
            COMMENT_STRIPPING_TEMPLATES.newTransformer().transform(normalized, result);
            return new DOMSource(result.getNode());
        } catch (TransformerConfigurationException e) {
            throw new ConfigurationException(e);
        } catch (TransformerException e) {
            throw new XMLUnitException(e);
        }
    }

    public boolean matches(String matched) {
        return matches(null, matched);
    }

    public boolean matches(final MatchDifference context, String matched) {
        boolean result = false;

        if (validMatcher) {
            try {
                Diff diff = diff(matched);
                result = !diff.hasDifferences();

                if (!result && context != null) {
                    context.addDifference(mockServerLogger, "xml match failed expected:{}found:{}failed because:{}", this.matcher, matched, diff.toString());
                }

            } catch (Throwable throwable) {
                // only an absent body, or one that cannot be read as XML, is a decided non-match
                if (matched != null && !CaughtMatchFailure.isCausedBy(throwable, SAXException.class, IOException.class)) {
                    return CaughtMatchFailure.undecided(mockServerLogger, context, throwable, "xml", this.matcher, matched);
                }
                if (context != null) {
                    context.addDifference(mockServerLogger, throwable, "xml match failed expected:{}found:{}failed because:{}", this.matcher, matched, throwable.getMessage());
                }
            }
        }

        return matcher.isNot() == (not == result);
    }

    public boolean isBlank() {
        return matcher == null || StringUtils.isBlank(matcher.getValue());
    }

    @Override
    @JsonIgnore
    protected String[] fieldsExcludedFromEqualsAndHashCode() {
        return EXCLUDED_FIELDS;
    }
}
