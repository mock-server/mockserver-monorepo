package org.mockserver.serialization.code;

import org.mockserver.mock.Expectation;
import org.mockserver.serialization.ExpectationSerializer;

import java.io.IOException;
import java.io.Writer;
import java.util.List;

/**
 * Generates copy-paste-ready JavaScript/TypeScript expectation code for the
 * MockServer Node.js client ({@code mockserver-client}).
 * <p>
 * Unlike the Java client (which requires the typed builder DSL, hence the
 * {@code ExpectationToJavaSerializer} family), the Node client accepts an
 * expectation as a plain JSON object via {@code mockAnyResponse(...)}. So the
 * "code" for JavaScript is simply each expectation's existing JSON
 * serialization embedded in a client call, preceded by the require preamble.
 * <p>
 * Example output for a single expectation:
 * <pre>
 * const { mockServerClient } = require('mockserver-client');
 *
 * mockServerClient("localhost", 1080).mockAnyResponse({
 *   "httpRequest" : { ... },
 *   "httpResponse" : { ... }
 * });
 * </pre>
 * One {@code mockAnyResponse(...)} call is emitted per expectation.
 * <p>
 * In an object literal a {@code "__proto__"} key sets the object's prototype instead of
 * adding a property, so the value would be lost. An expectation whose JSON holds that key
 * (a header, query parameter or cookie can be named it) is instead embedded as a string
 * literal and parsed with {@code JSON.parse}, which keeps it as an ordinary property.
 *
 * @author jamesdbloom
 */
public class ExpectationToJavaScriptSerializer {

    private static final String NEW_LINE = "\n";
    private static final String PROTO_KEY = "\"__proto__\"";

    private final ExpectationSerializer expectationSerializer;

    public ExpectationToJavaScriptSerializer(ExpectationSerializer expectationSerializer) {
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
        output.append("const { mockServerClient } = require('mockserver-client');").append(NEW_LINE);
        if (expectations != null) {
            for (Expectation expectation : expectations) {
                GeneratedCode.flush(output, writer);
                if (expectation == null) {
                    continue;
                }
                output.append(NEW_LINE);
                output.append("mockServerClient(\"localhost\", 1080).mockAnyResponse(");
                if (holdsProtoKey(expectation)) {
                    output.append("JSON.parse(\"");
                    GeneratedCode.flush(output, writer);
                    expectationSerializer.serialize(expectation, javaScriptStringEscaped(writer));
                    output.append("\")");
                } else {
                    GeneratedCode.flush(output, writer);
                    expectationSerializer.serialize(expectation, writer);
                }
                output.append(");").append(NEW_LINE);
            }
        }
        GeneratedCode.flush(output, writer);
    }

    /**
     * Whether the expectation's JSON contains the text {@code "__proto__"}, which every such key does; a
     * string value that happens to hold it as well is embedded the same way, which is merely more verbose.
     */
    private boolean holdsProtoKey(Expectation expectation) {
        boolean[] found = new boolean[1];
        expectationSerializer.serialize(expectation, new GeneratedCode.CharWriter() {
            private int matched;

            @Override
            public void write(int c) {
                if (c == PROTO_KEY.charAt(matched)) {
                    matched++;
                } else {
                    matched = c == PROTO_KEY.charAt(0) ? 1 : 0;
                }
                if (matched == PROTO_KEY.length()) {
                    found[0] = true;
                    matched = 1;
                }
            }
        });
        return found[0];
    }

    /**
     * Escapes what is written for a double-quoted JavaScript string literal.
     */
    private static Writer javaScriptStringEscaped(Writer writer) {
        return new GeneratedCode.CharWriter() {
            @Override
            public void write(int c) throws IOException {
                if (c == '"' || c == '\\') {
                    writer.write('\\');
                    writer.write(c);
                } else if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                    writer.write(String.format("\\u%04x", c));
                } else {
                    writer.write(c);
                }
            }
        };
    }
}
