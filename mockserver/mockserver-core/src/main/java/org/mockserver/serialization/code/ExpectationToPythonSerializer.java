package org.mockserver.serialization.code;

import org.mockserver.mock.Expectation;
import org.mockserver.serialization.ExpectationSerializer;

import java.io.Writer;
import java.util.List;

/**
 * Generates copy-paste-ready Python expectation code for the MockServer Python
 * client ({@code mockserver}).
 * <p>
 * The Python client accepts an expectation as a dict via
 * {@code Expectation.from_dict(...)} passed to {@code client.upsert(...)}. To
 * keep the embedded payload byte-identical to {@code format=JSON} (and avoid
 * fragile JSON-token-to-Python-literal translation of {@code true}/{@code false}/
 * {@code null}), each expectation's JSON is embedded as a raw (prefix {@code r})
 * triple-quoted string parsed at runtime with {@code json.loads(...)}. The raw
 * prefix keeps every backslash escape in the JSON for {@code json.loads} to decode.
 * <p>
 * Example output for a single expectation:
 * <pre>
 * import json
 * from mockserver import MockServerClient, Expectation
 *
 * client = MockServerClient("localhost", 1080)
 *
 * client.upsert(Expectation.from_dict(json.loads(r&quot;&quot;&quot;{ ... }&quot;&quot;&quot;)))
 * </pre>
 * One {@code client.upsert(...)} call is emitted per expectation.
 *
 * @author jamesdbloom
 */
public class ExpectationToPythonSerializer {

    private static final String NEW_LINE = "\n";
    private static final String QUOTE = "\"";
    // Python triple-quote delimiter, built by concatenation so the source never contains a
    // three-consecutive-escaped-quote token sequence (which trips the checkstyle Java parser).
    private static final String TRIPLE_QUOTE = QUOTE + QUOTE + QUOTE;

    private final ExpectationSerializer expectationSerializer;

    public ExpectationToPythonSerializer(ExpectationSerializer expectationSerializer) {
        this.expectationSerializer = expectationSerializer;
    }

    public String serialize(List<Expectation> expectations) {
        return GeneratedCode.toString(writer -> serialize(expectations, writer));
    }

    /**
     * As {@link #serialize(List)}, writing the code for one expectation at a time to {@code writer}.
     */
    public void serialize(List<Expectation> expectations, Writer writer) {
        StringBuilder output = new StringBuilder();
        output.append("import json").append(NEW_LINE);
        output.append("from mockserver import MockServerClient, Expectation").append(NEW_LINE);
        output.append(NEW_LINE);
        output.append("client = MockServerClient(\"localhost\", 1080)").append(NEW_LINE);
        if (expectations != null) {
            for (Expectation expectation : expectations) {
                GeneratedCode.flush(output, writer);
                if (expectation == null) {
                    continue;
                }
                output.append(NEW_LINE);
                output.append("client.upsert(Expectation.from_dict(json.loads(r").append(TRIPLE_QUOTE);
                // The raw literal holds the JSON verbatim: Jackson escapes every value double-quote, so
                // the JSON never contains three consecutive double-quotes, and it ends with a closing
                // brace, so the literal can be neither terminated early nor end in a backslash.
                GeneratedCode.flush(output, writer);
                expectationSerializer.serialize(expectation, writer);
                output.append(TRIPLE_QUOTE).append(")))").append(NEW_LINE);
            }
        }
        GeneratedCode.flush(output, writer);
    }
}
