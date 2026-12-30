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

import java.util.List;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.core.Is.is;

/**
 * Finding the plain-object response bodies runs before any of a spec's size limits, so it must cost no more than
 * linear in the spec, however many places refer to one long response, path item or schema {@code $ref} chain.
 */
public class OpenAPIPlainObjectBodyLocationsTest {

    private static final int CHAIN = 20_000;
    // a walk repeated per reference takes tens of seconds here; one walk per chain takes milliseconds
    private static final long GENEROUS_MILLIS = 5_000;

    @Test
    public void shouldFollowALongResponseChainOnceForEveryResponseThatRefersToIt() {
        Components components = new Components();
        for (int i = 0; i < CHAIN - 1; i++) {
            components.addResponses("R" + i, new ApiResponse().$ref("#/components/responses/R" + (i + 1)));
        }
        components.addResponses("R" + (CHAIN - 1), plainObjectResponse());
        Paths paths = new Paths();
        for (int i = 0; i < CHAIN; i++) {
            paths.addPathItem("/p" + i, new PathItem().get(new Operation().responses(new ApiResponses().addApiResponse("200", new ApiResponse().$ref("#/components/responses/R0")))));
        }

        assertFoundOnePerPathQuickly(new OpenAPI().components(components).paths(paths));
    }

    @Test
    public void shouldFollowALongPathItemChainOnceForEveryPathThatRefersToIt() {
        Components components = new Components();
        for (int i = 0; i < CHAIN - 1; i++) {
            components.addPathItem("P" + i, new PathItem().$ref("#/components/pathItems/P" + (i + 1)));
        }
        components.addPathItem("P" + (CHAIN - 1), new PathItem().get(new Operation().responses(new ApiResponses().addApiResponse("200", plainObjectResponse()))));
        Paths paths = new Paths();
        for (int i = 0; i < CHAIN; i++) {
            paths.addPathItem("/p" + i, new PathItem().$ref("#/components/pathItems/P0"));
        }

        assertFoundOnePerPathQuickly(new OpenAPI().components(components).paths(paths));
    }

    @Test
    public void shouldFollowALongSchemaChainOnceForEveryMediaTypeThatRefersToIt() {
        Components components = new Components();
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

        assertFoundQuickly(new OpenAPI().components(components).paths(paths), mediaTypes);
    }

    private static ApiResponse plainObjectResponse() {
        return new ApiResponse().content(new Content().addMediaType("application/json", new MediaType().schema(new ObjectSchema().required(List.of("a")))));
    }

    private static void assertFoundOnePerPathQuickly(OpenAPI openAPI) {
        assertFoundQuickly(openAPI, CHAIN);
    }

    private static void assertFoundQuickly(OpenAPI openAPI, int expectedLocations) {
        long start = System.nanoTime();
        Set<OpenAPIParser.PlainObjectBodyLocation> locations = OpenAPIParser.plainObjectBodyLocations(openAPI);
        long millis = (System.nanoTime() - start) / 1_000_000;

        assertThat(locations.size(), is(expectedLocations));
        assertThat(millis, lessThan(GENEROUS_MILLIS));
    }
}
