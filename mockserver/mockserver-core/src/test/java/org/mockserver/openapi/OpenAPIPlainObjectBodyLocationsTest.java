package org.mockserver.openapi;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.core.Is.is;

/**
 * Finding the plain-object response bodies runs before any of a spec's size limits, so it must cost no more than
 * linear in the spec, however many places refer to one long response, path item or schema {@code $ref} chain.
 */
public class OpenAPIPlainObjectBodyLocationsTest {

    private static final int CHAIN = 20_000;

    @Test
    public void shouldFollowALongResponseChainOnceForEveryResponseThatRefersToIt() {
        Components components = new Components();
        CountingMap<ApiResponse> responses = new CountingMap<>();
        components.setResponses(responses);
        for (int i = 0; i < CHAIN - 1; i++) {
            components.addResponses("R" + i, new ApiResponse().$ref("#/components/responses/R" + (i + 1)));
        }
        components.addResponses("R" + (CHAIN - 1), plainObjectResponse());
        Paths paths = new Paths();
        for (int i = 0; i < CHAIN; i++) {
            paths.addPathItem("/p" + i, new PathItem().get(new Operation().responses(new ApiResponses().addApiResponse("200", new ApiResponse().$ref("#/components/responses/R0")))));
        }

        assertFoundWalkingEachLinkOnce(new OpenAPI().components(components).paths(paths), CHAIN, responses, CHAIN);
    }

    @Test
    public void shouldFollowALongPathItemChainOnceForEveryPathThatRefersToIt() {
        Components components = new Components();
        CountingMap<PathItem> pathItems = new CountingMap<>();
        components.setPathItems(pathItems);
        for (int i = 0; i < CHAIN - 1; i++) {
            components.addPathItem("P" + i, new PathItem().$ref("#/components/pathItems/P" + (i + 1)));
        }
        components.addPathItem("P" + (CHAIN - 1), new PathItem().get(new Operation().responses(new ApiResponses().addApiResponse("200", plainObjectResponse()))));
        Paths paths = new Paths();
        for (int i = 0; i < CHAIN; i++) {
            paths.addPathItem("/p" + i, new PathItem().$ref("#/components/pathItems/P0"));
        }

        assertFoundWalkingEachLinkOnce(new OpenAPI().components(components).paths(paths), CHAIN, pathItems, CHAIN);
    }

    @Test
    @SuppressWarnings("rawtypes")
    public void shouldFollowALongSchemaChainOnceForEveryMediaTypeThatRefersToIt() {
        Components components = new Components();
        CountingMap<Schema> schemas = new CountingMap<>();
        components.setSchemas(schemas);
        int depth = 10_000;
        for (int i = 0; i < depth - 1; i++) {
            components.addSchemas("S" + i, new Schema<>().$ref("#/components/schemas/S" + (i + 1)));
        }
        components.addSchemas("S" + (depth - 1), new ObjectSchema().required(List.of("a")));
        Paths paths = new Paths();
        int mediaTypes = 40_000;
        for (int i = 0; i < mediaTypes; i++) {
            MediaType ownMediaType = new MediaType().schema(new Schema<>().$ref("#/components/schemas/S0"));
            paths.addPathItem("/p" + i, new PathItem().get(new Operation().responses(new ApiResponses().addApiResponse("200", new ApiResponse().content(new Content().addMediaType("application/json", ownMediaType))))));
        }

        assertFoundWalkingEachLinkOnce(new OpenAPI().components(components).paths(paths), mediaTypes, schemas, depth);
    }

    private static ApiResponse plainObjectResponse() {
        return new ApiResponse().content(new Content().addMediaType("application/json", new MediaType().schema(new ObjectSchema().required(List.of("a")))));
    }

    /** a walk repeated per reference looks each link up once per reference, so links times references in all */
    private static void assertFoundWalkingEachLinkOnce(OpenAPI openAPI, int expectedLocations, CountingMap<?> chain, long links) {
        Set<OpenAPIParser.PlainObjectBodyLocation> locations = OpenAPIParser.plainObjectBodyLocations(openAPI);

        assertThat(locations.size(), is(expectedLocations));
        assertThat(chain.lookups, allOf(greaterThan(0L), lessThanOrEqualTo(links)));
    }

    /** the components of one kind, counting how often a chain's link is looked up */
    private static final class CountingMap<V> extends LinkedHashMap<String, V> {
        private long lookups;

        @Override
        public V get(Object key) {
            lookups++;
            return super.get(key);
        }
    }
}
