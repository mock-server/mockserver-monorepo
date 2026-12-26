package org.mockserver.matchers;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.apache.commons.lang3.StringUtils;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.NottableString;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.xmlunit.builder.DiffBuilder;
import org.xmlunit.builder.Input;
import org.xmlunit.diff.DefaultNodeMatcher;
import org.xmlunit.diff.Diff;
import org.xmlunit.diff.DifferenceEvaluators;
import org.xmlunit.diff.ElementSelectors;
import org.xmlunit.placeholder.PlaceholderDifferenceEvaluator;
import org.xmlunit.util.DocumentBuilderFactoryConfigurer;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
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
    private static final DocumentBuilderFactory DOCUMENT_BUILDER_FACTORY = depthLimitedDocumentBuilderFactory();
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
            XMLInputFactory inputFactory = XMLInputFactory.newInstance();
            inputFactory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
            inputFactory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
            reader = inputFactory.createXMLStreamReader(new StringReader(xml));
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

    private DiffBuilder createDiffBuilder() {
        DiffBuilder diffBuilder = DiffBuilder.compare(Input.fromString(this.matcher.getValue()));
        if (DOCUMENT_BUILDER_FACTORY != null) {
            diffBuilder = diffBuilder.withDocumentBuilderFactory(DOCUMENT_BUILDER_FACTORY);
        }
        return diffBuilder
            .ignoreComments()
            .ignoreWhitespace()
            .normalizeWhitespace()
            .checkForSimilar()
            .withNodeMatcher(new DefaultNodeMatcher(ElementSelectors.byName))
            .withDifferenceEvaluator(DifferenceEvaluators.chain(new PlaceholderDifferenceEvaluator(), DifferenceEvaluators.Default));
    }

    public boolean matches(String matched) {
        return matches(null, matched);
    }

    public boolean matches(final MatchDifference context, String matched) {
        boolean result = false;

        if (validMatcher) {
            try {
                Diff diff = createDiffBuilder().withTest(Input.fromString(matched)).build();
                result = !diff.hasDifferences();

                if (!result && context != null) {
                    context.addDifference(mockServerLogger, "xml match failed expected:{}found:{}failed because:{}", this.matcher, matched, diff.toString());
                }

            } catch (Throwable throwable) {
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
