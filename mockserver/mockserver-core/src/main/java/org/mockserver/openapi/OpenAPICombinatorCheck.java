package org.mockserver.openapi;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.callbacks.Callback;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponse;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bounds the work of combining a spec's allOf, anyOf and oneOf schemas, before swagger-parser does it. Combining a
 * schema takes work in proportion to the number of paths through the combined schemas below it, which shared
 * {@code $ref}s can make exponential in the size of the spec, so the paths below every combined schema are counted,
 * through the shared schemas once each, against the spec's reference growth limit.
 */
final class OpenAPICombinatorCheck {

    private final Map<String, Schema> componentSchemas;
    private final long limit;
    private final Map<Schema<?>, Long> pathsBelow = new IdentityHashMap<>();
    private final Set<Schema<?>> counting = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Deque<Schema<?>> toVisit = new ArrayDeque<>();
    private long steps;

    private OpenAPICombinatorCheck(Map<String, Schema> componentSchemas, long limit) {
        this.componentSchemas = componentSchemas;
        this.limit = limit;
    }

    static void check(OpenAPI openAPI, CheckedOpenAPIV3Parser parser) {
        if (openAPI == null) {
            return;
        }
        Components components = openAPI.getComponents();
        OpenAPIExpansionLimits limits = parser.limits();
        long size = parser.documentCharacters();
        long limit = limits.limit(size, limits.referenceGrowth());
        OpenAPICombinatorCheck check = new OpenAPICombinatorCheck(components != null && components.getSchemas() != null ? components.getSchemas() : Map.of(), limit);
        if (!check.withinLimit(openAPI)) {
            throw parser.refuse(new OpenAPISpecTooLargeException("combining its allOf, anyOf and oneOf schemas would take more than " + limit + " steps, " + limits.describe("maxOpenAPIReferenceGrowth", limits.referenceGrowth(), size)));
        }
    }

    private boolean withinLimit(OpenAPI openAPI) {
        Components components = openAPI.getComponents();
        if (components != null) {
            schemas(components.getSchemas());
            if (components.getParameters() != null) {
                components.getParameters().values().forEach(this::parameter);
            }
            if (components.getRequestBodies() != null) {
                components.getRequestBodies().values().forEach(this::requestBody);
            }
            if (components.getResponses() != null) {
                components.getResponses().values().forEach(this::response);
            }
            headers(components.getHeaders());
            if (components.getCallbacks() != null) {
                components.getCallbacks().values().forEach(this::callback);
            }
            if (components.getPathItems() != null) {
                components.getPathItems().values().forEach(this::pathItem);
            }
        }
        if (openAPI.getPaths() != null) {
            openAPI.getPaths().values().forEach(this::pathItem);
        }
        if (openAPI.getWebhooks() != null) {
            openAPI.getWebhooks().values().forEach(this::pathItem);
        }
        while (!toVisit.isEmpty()) {
            Schema<?> schema = toVisit.pop();
            if (isCombined(schema)) {
                steps = OpenAPISchemaExpansion.add(steps, pathsBelow(schema));
                if (steps > limit) {
                    return false;
                }
            }
            schemas(schema.getProperties());
            schemas(schema.getPatternProperties());
            schema(schema.getItems());
            schema(schema.getNot());
            schemas(schema.getAllOf());
            schemas(schema.getAnyOf());
            schemas(schema.getOneOf());
            schemas(schema.getPrefixItems());
            if (schema.getAdditionalProperties() instanceof Schema<?> additionalProperties) {
                schema(additionalProperties);
            }
        }
        return true;
    }

    /**
     * The paths through the combined schemas from this one down, following {@code $ref}s to component schemas; a
     * schema already on the path being counted counts once.
     */
    private long pathsBelow(Schema<?> schema) {
        Long known = pathsBelow.get(schema);
        if (known != null) {
            return known;
        }
        if (!counting.add(schema)) {
            return 1;
        }
        long paths = 1;
        if (schema.get$ref() != null) {
            Schema<?> referenced = referenced(schema.get$ref());
            if (referenced != null) {
                paths = pathsBelow(referenced);
            }
        } else {
            paths = add(paths, schema.getAllOf());
            paths = add(paths, schema.getAnyOf());
            paths = add(paths, schema.getOneOf());
        }
        counting.remove(schema);
        pathsBelow.put(schema, paths);
        return paths;
    }

    private long add(long paths, List<Schema> members) {
        if (members != null) {
            for (Schema<?> member : members) {
                if (member != null) {
                    paths = OpenAPISchemaExpansion.add(paths, pathsBelow(member));
                }
            }
        }
        return paths;
    }

    private Schema<?> referenced(String reference) {
        // looked up by the name after the last '/', as swagger-parser looks it up when it combines them
        return reference.startsWith("#/") ? componentSchemas.get(reference.substring(reference.lastIndexOf('/') + 1)) : null;
    }

    private static boolean isCombined(Schema<?> schema) {
        return isNotEmpty(schema.getAllOf()) || isNotEmpty(schema.getAnyOf()) || isNotEmpty(schema.getOneOf());
    }

    private static boolean isNotEmpty(List<?> list) {
        return list != null && !list.isEmpty();
    }

    private void schema(Schema<?> schema) {
        if (schema != null && seen.add(schema)) {
            toVisit.push(schema);
        }
    }

    private void schemas(Map<String, Schema> schemas) {
        if (schemas != null) {
            schemas.values().forEach(this::schema);
        }
    }

    private void schemas(Collection<Schema> schemas) {
        if (schemas != null) {
            schemas.forEach(this::schema);
        }
    }

    private void content(Content content) {
        if (content != null) {
            for (MediaType mediaType : content.values()) {
                if (mediaType != null) {
                    schema(mediaType.getSchema());
                }
            }
        }
    }

    private void parameter(Parameter parameter) {
        if (parameter != null) {
            schema(parameter.getSchema());
            content(parameter.getContent());
        }
    }

    private void requestBody(RequestBody requestBody) {
        if (requestBody != null) {
            content(requestBody.getContent());
        }
    }

    private void response(ApiResponse response) {
        if (response != null) {
            content(response.getContent());
            headers(response.getHeaders());
        }
    }

    private void headers(Map<String, Header> headers) {
        if (headers != null) {
            for (Header header : headers.values()) {
                if (header != null) {
                    schema(header.getSchema());
                    content(header.getContent());
                }
            }
        }
    }

    private void callback(Callback callback) {
        if (callback != null) {
            callback.values().forEach(this::pathItem);
        }
    }

    private void pathItem(PathItem pathItem) {
        if (pathItem == null || !seen.add(pathItem)) {
            return;
        }
        if (pathItem.getParameters() != null) {
            pathItem.getParameters().forEach(this::parameter);
        }
        for (Operation operation : pathItem.readOperations()) {
            if (operation.getParameters() != null) {
                operation.getParameters().forEach(this::parameter);
            }
            requestBody(operation.getRequestBody());
            if (operation.getResponses() != null) {
                operation.getResponses().values().forEach(this::response);
            }
            if (operation.getCallbacks() != null) {
                operation.getCallbacks().values().forEach(this::callback);
            }
        }
    }
}
