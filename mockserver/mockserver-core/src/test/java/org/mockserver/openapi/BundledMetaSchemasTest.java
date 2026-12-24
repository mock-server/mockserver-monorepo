package org.mockserver.openapi;

import com.google.common.hash.Hashing;
import org.junit.Test;

import java.net.URI;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

public class BundledMetaSchemasTest {

    // SHA-256 of each document as json-schema.org serves it; a validator upgrade that changes a bundled copy fails here
    private static final Map<String, String> PUBLISHED_SHA_256 = Map.of(
        "draft-04/schema", "e1489d0b4755f02793302591d3fcb8f07b6893a82a94f24895f8e4edf11b82e2",
        "draft-06/schema", "0064e880ba214bff1cee511e678fbe48c9826dd359e91e2423fc36de67b2ebe1",
        "draft-07/schema", "692e1d165e47afcb5f11b2ce1c639635ffa834035d6ecb6bcf3087481dae8404",
        "draft/2019-09/schema", "7b761b3e121f0a0ca1ea2a0b8e2cc856bcf801604b8268d71bacaa202bc0c13b",
        "draft/2020-12/schema", "41da76f5afb7ce062d248f762463a92f7ca47e4e0f905b224ba6afeef91ded0f"
    );

    @Test
    public void shouldServeTheDocumentJsonSchemaOrgPublishesForEachDraft() {
        PUBLISHED_SHA_256.forEach((path, sha256) -> {
            for (String scheme : new String[]{"http", "https"}) {
                Optional<byte[]> content = BundledMetaSchemas.bundledContent(URI.create(scheme + "://json-schema.org/" + path));
                assertThat(scheme + " " + path, content.isPresent(), is(true));
                assertThat(scheme + " " + path, Hashing.sha256().hashBytes(content.get()).toString(), is(sha256));
            }
        });
    }

    @Test
    public void shouldIgnoreTheFragmentAndDefaultPort() {
        assertThat(BundledMetaSchemas.bundledContent(URI.create("http://json-schema.org/draft-04/schema#")).isPresent(), is(true));
        assertThat(BundledMetaSchemas.bundledContent(URI.create("http://JSON-SCHEMA.org:80/draft-04/schema#/definitions/positiveInteger")).isPresent(), is(true));
        assertThat(BundledMetaSchemas.bundledContent(URI.create("https://json-schema.org:443/draft-07/schema")).isPresent(), is(true));
    }

    @Test
    public void shouldNotServeAnyOtherDocument() {
        for (String uri : new String[]{
            "http://json-schema.org/draft-04/hyper-schema",
            "https://json-schema.org/draft/2020-12/meta/core",
            "https://json-schema.org/draft-04/schema/",
            "https://json-schema.org/draft-04/../draft-04/schema",
            "http://json-schema.org/draft-04/schema?x=1",
            "http://json-schema.org:8080/draft-04/schema",
            "http://user@json-schema.org/draft-04/schema",
            "http://www.json-schema.org/draft-04/schema",
            "http://json-schema.org.example.com/draft-04/schema",
            "ftp://json-schema.org/draft-04/schema",
            "file:/draft-04/schema",
            "classpath:draft-04/schema"
        }) {
            assertThat(uri, BundledMetaSchemas.bundledContent(URI.create(uri)).isPresent(), is(false));
        }
    }

    @Test
    public void shouldInstallOnlyForASpecThatCouldReferToAMetaSchema() {
        assertThat(BundledMetaSchemas.mayReferToMetaSchema(null), is(false));
        assertThat(BundledMetaSchemas.mayReferToMetaSchema("openapi: 3.0.0\npaths: {}\n"), is(false));
        assertThat(BundledMetaSchemas.mayReferToMetaSchema("openapi: 3.0.0\nx: { $ref: 'http://JSON-SCHEMA.org/draft-04/schema' }\n"), is(true));
        assertThat(BundledMetaSchemas.mayReferToMetaSchema("https://example.com/v3/api-docs"), is(true));
        assertThat(BundledMetaSchemas.mayReferToMetaSchema("org/mockserver/openapi/mock-server-openapi-embedded-model.yaml"), is(true));
        assertThat(BundledMetaSchemas.mayReferToMetaSchema("/specs/petstore.json"), is(true));
    }

    @Test
    public void shouldInstallForAnInlineSpecThatEscapesTheHost() {
        // JSON u escapes, YAML x and U escapes, and a YAML escaped line break that joins "json-" and "schema.org"
        assertThat(BundledMetaSchemas.mayReferToMetaSchema("{ \"$ref\": \"http://json\\u002dschema.org/draft-04/schema\" }"), is(true));
        assertThat(BundledMetaSchemas.mayReferToMetaSchema("x: { $ref: \"http://json\\x2Dschema\\x2eorg/draft-04/schema\" }\n"), is(true));
        assertThat(BundledMetaSchemas.mayReferToMetaSchema("x: { $ref: \"http://json\\U0000002dschema.org/draft-04/schema\" }\n"), is(true));
        assertThat(BundledMetaSchemas.mayReferToMetaSchema("x: { $ref: \"http://json-\\\n  schema.org/draft-04/schema\" }\n"), is(true));
        assertThat(BundledMetaSchemas.mayReferToMetaSchema("x: { $ref: \"http://json-\\\r\n  schema.org/draft-04/schema\" }\r\n"), is(true));
        // a regular expression's escapes cannot spell a host
        assertThat(BundledMetaSchemas.mayReferToMetaSchema("x: { type: string, pattern: '^\\d+\\.\\w*$' }\n"), is(false));
    }
}
