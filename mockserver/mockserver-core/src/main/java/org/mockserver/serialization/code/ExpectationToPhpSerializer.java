package org.mockserver.serialization.code;

import org.mockserver.mock.Expectation;
import org.mockserver.serialization.ExpectationSerializer;

import java.io.Writer;
import java.util.List;

/**
 * Generates copy-paste-ready PHP expectation code for the MockServer PHP client
 * ({@code mock-server/mockserver-client}).
 * <p>
 * Following the same JSON-wrap pattern as the JavaScript/Python generators, the
 * generated code embeds each expectation's existing JSON serialization (the
 * same bytes produced by {@code format=JSON}) in a PHP nowdoc, decodes it with
 * a {@code $decode} helper emitted once at the top, reconstructs it via
 * {@code Expectation::fromArray(...)} and passes it to
 * {@code $client->upsertExpectation(...)}.
 * <p>
 * {@code $decode} gives the arrays {@code json_decode(..., true)} gives, except
 * that an empty JSON object (or one keyed 0..n-1) stays a {@code \stdClass}:
 * {@code json_decode(..., true)} turns a match-all {@code httpRequest} into an
 * empty array, which the client sends as {@code []} and the server rejects. It
 * uses only built-in PHP, so the code runs on released clients too.
 * <p>
 * Verified against the PHP client source:
 * <ul>
 *   <li>{@code new MockServerClient('localhost', 1080)} ({@code MockServer\MockServerClient})</li>
 *   <li>{@code public function upsertExpectation(Expectation $expectation): array}</li>
 *   <li>{@code Expectation::fromArray(array $data): self} (added alongside this generator)</li>
 * </ul>
 * <p>
 * The JSON is embedded in a PHP nowdoc ({@code <<<'JSON' ... JSON}). A nowdoc
 * performs no variable interpolation or escape processing, so the JSON is
 * preserved verbatim. The closing delimiter is the literal token {@code JSON}
 * alone on a line; Jackson's serialized JSON can never produce such a line
 * (every line is part of structural JSON whose string values are escaped and
 * quoted), so the nowdoc cannot be terminated early by expectation content.
 * Example output:
 * <pre>
 * &lt;?php
 *
 * use MockServer\MockServerClient;
 * use MockServer\Expectation;
 *
 * $client = new MockServerClient('localhost', 1080);
 *
 * $decode = static function (string $json): array { ... };
 *
 * $client-&gt;upsertExpectation(Expectation::fromArray($decode(&lt;&lt;&lt;'JSON'
 * { ... }
 * JSON)));
 * </pre>
 *
 * @author jamesdbloom
 */
public class ExpectationToPhpSerializer {

    private static final String NEW_LINE = "\n";
    private static final String NOWDOC_DELIMITER = "JSON";
    private static final String DECODE_HELPER = String.join(NEW_LINE,
        "// json_decode(..., true), except that an empty JSON object stays an object, so it is sent back as {} not []",
        "$decode = static function (string $json): array {",
        "    $shape = static function ($value) use (&$shape) {",
        "        if (is_array($value)) {",
        "            return array_map($shape, $value);",
        "        }",
        "        if ($value instanceof \\stdClass) {",
        "            $array = array_map($shape, get_object_vars($value));",
        "            return array_is_list($array) ? (object) $array : $array;",
        "        }",
        "        return $value;",
        "    };",
        "    return (array) $shape(json_decode($json, false, 512, JSON_THROW_ON_ERROR));",
        "};",
        "");

    private final ExpectationSerializer expectationSerializer;

    public ExpectationToPhpSerializer(ExpectationSerializer expectationSerializer) {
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
        output.append("<?php").append(NEW_LINE);
        output.append(NEW_LINE);
        output.append("use MockServer\\MockServerClient;").append(NEW_LINE);
        output.append("use MockServer\\Expectation;").append(NEW_LINE);
        output.append(NEW_LINE);
        output.append("$client = new MockServerClient('localhost', 1080);").append(NEW_LINE);
        output.append(NEW_LINE);
        output.append(DECODE_HELPER);
        if (expectations != null) {
            for (Expectation expectation : expectations) {
                GeneratedCode.flush(output, writer);
                if (expectation == null) {
                    continue;
                }
                output.append(NEW_LINE);
                output.append("$client->upsertExpectation(Expectation::fromArray($decode(<<<'").append(NOWDOC_DELIMITER).append("'").append(NEW_LINE);
                GeneratedCode.flush(output, writer);
                expectationSerializer.serialize(expectation, writer);
                output.append(NEW_LINE);
                output.append(NOWDOC_DELIMITER).append(")));").append(NEW_LINE);
            }
        }
        GeneratedCode.flush(output, writer);
    }
}
