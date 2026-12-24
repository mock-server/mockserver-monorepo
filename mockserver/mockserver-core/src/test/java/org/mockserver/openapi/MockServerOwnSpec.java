package org.mockserver.openapi;

import org.mockserver.file.FileReader;
import org.mockserver.logging.MockServerLogger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.regex.Pattern;

/**
 * MockServer's own OpenAPI specification, for tests that import it. The embedded copy is identical to
 * the published website copy (see {@link OpenApiSpecSyncTest}).
 */
public final class MockServerOwnSpec {

    public static final String EMBEDDED_SPEC = "org/mockserver/openapi/mock-server-openapi-embedded-model.yaml";

    private static final String REMOTE_META_SCHEMA_REF = "$ref: http://json-schema.org/draft-04/schema";
    private static final int REMOTE_META_SCHEMA_REF_COUNT = 3;
    private static final Pattern NON_LOCAL_REF = Pattern.compile("\\$ref['\"]?:\\s*+['\"]?+(?!#)");

    private MockServerOwnSpec() {
    }

    /**
     * The spec with its {@code $ref}s to the remote JSON Schema meta-schema replaced by {@code type: object},
     * so parsing it makes no network request.
     */
    public static String hermeticSpec() {
        String spec = replaceMetaSchemaRefs("type: object");
        if (NON_LOCAL_REF.matcher(spec).find()) {
            throw new IllegalStateException(EMBEDDED_SPEC + " has a $ref that is not local, so importing it in a test would fetch it");
        }
        return spec;
    }

    /**
     * The spec with its {@code $ref}s to the remote meta-schema pointed at a loopback port that refuses
     * connections, so they fail to resolve as they do offline, without a request leaving the machine.
     */
    public static String specWithUnreachableMetaSchema() throws IOException {
        int closedPort;
        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = serverSocket.getLocalPort();
        }
        String spec = replaceMetaSchemaRefs("$ref: http://127.0.0.1:" + closedPort + "/schema");
        if (NON_LOCAL_REF.matcher(spec).results().count() != REMOTE_META_SCHEMA_REF_COUNT) {
            throw new IllegalStateException(EMBEDDED_SPEC + " has a $ref that is not local besides the meta-schema ones");
        }
        return spec;
    }

    public static int operationCount(String spec) {
        return OpenAPIParser.buildOpenAPI(spec, new MockServerLogger(MockServerOwnSpec.class), null).getPaths().values().stream()
            .mapToInt(pathItem -> pathItem.readOperations().size())
            .sum();
    }

    private static String replaceMetaSchemaRefs(String replacement) {
        String spec = FileReader.readFileFromClassPathOrPath(EMBEDDED_SPEC);
        int count = spec.split(Pattern.quote(REMOTE_META_SCHEMA_REF), -1).length - 1;
        if (count != REMOTE_META_SCHEMA_REF_COUNT) {
            throw new IllegalStateException(EMBEDDED_SPEC + " has " + count + " $refs to the remote meta-schema, expected " + REMOTE_META_SCHEMA_REF_COUNT);
        }
        return spec.replace(REMOTE_META_SCHEMA_REF, replacement);
    }
}
