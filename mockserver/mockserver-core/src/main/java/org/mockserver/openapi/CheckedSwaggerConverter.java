package org.mockserver.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.models.Swagger;
import io.swagger.parser.SwaggerParser;
import io.swagger.parser.Swagger20Parser;
import io.swagger.parser.SwaggerResolver;
import io.swagger.parser.util.SwaggerDeserializationResult;
import io.swagger.v3.core.util.Yaml;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.converter.SwaggerConverter;
import io.swagger.v3.parser.core.models.AuthorizationValue;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * swagger-parser's reader for Swagger 2 specs, checking the spec document, each document it references and the work
 * of combining its schemas, as {@link CheckedOpenAPIV3Parser} does for OpenAPI 3. It reads and resolves as
 * swagger-parser's {@code SwaggerConverter.readLocation} and {@code SwaggerParser.readWithInfo} do, through readers
 * whose store of referenced documents checks each one.
 */
final class CheckedSwaggerConverter extends SwaggerConverter {
    // read by swagger-parser's Swagger 2 ResolverCache.loadRef before it reads a referenced document
    private static final String REFERENCED_DOCUMENTS_FIELD = "externalFileCache";
    // where its loadRef stores what it builds from a referenced document, once per distinct reference
    private static final String BUILT_REFERENCES_FIELD = "resolutionCache";

    private final CheckedOpenAPIV3Parser checks;

    CheckedSwaggerConverter(CheckedOpenAPIV3Parser checks) {
        this.checks = checks;
    }

    @Override
    public SwaggerParseResult readLocation(String url, List<AuthorizationValue> auth, ParseOptions options) {
        boolean resolve = options != null && options.isResolve();
        return readResult(readWithInfo(url, convert(auth), resolve), auth, options);
    }

    private SwaggerDeserializationResult readWithInfo(String location, List<io.swagger.models.auth.AuthorizationValue> auths, boolean resolve) {
        if (location == null) {
            return null;
        }
        location = location.replaceAll("\\\\", "/");
        List<io.swagger.parser.SwaggerParserExtension> extensions = new SwaggerParser().getExtensions();
        SwaggerDeserializationResult result = new SwaggerDeserializationResult();
        List<SwaggerDeserializationResult> results = new ArrayList<>();
        if (auths == null) {
            auths = new ArrayList<>();
        }
        try {
            result = new CheckedSwagger20Parser(checks).readWithInfo(location, auths);
            if (checks.isRefused()) {
                return result;
            }
            if (isSwagger2(result)) {
                if (resolve) {
                    result.setSwagger(resolver(result.getSwagger(), auths, location).resolve());
                }
                return result;
            }
            for (io.swagger.parser.SwaggerParserExtension extension : extensions) {
                io.swagger.parser.SwaggerParserExtension reader = extension.getClass() == Swagger20Parser.class ? new CheckedSwagger20Parser(checks) : extension;
                result = reader.readWithInfo(location, auths);
                if (isSwagger2(result)) {
                    return result;
                }
                results.add(result);
            }
            if (result == null) {
                result = new SwaggerDeserializationResult().message("The swagger definition could not be read");
            }
        } catch (Exception exception) {
            result.message(exception.getMessage());
        }
        if (result.getMessages() == null && result.getSwagger() == null) {
            for (SwaggerDeserializationResult each : results) {
                if (each.getMessages() != null && each.getSwagger() != null) {
                    result.setMessages(each.getMessages());
                }
            }
        }
        return result;
    }

    private static boolean isSwagger2(SwaggerDeserializationResult result) {
        return result != null && result.getSwagger() != null && "2.0".equals(result.getSwagger().getSwagger());
    }

    private SwaggerResolver resolver(Swagger swagger, List<io.swagger.models.auth.AuthorizationValue> auths, String location) {
        SwaggerResolver resolver = new SwaggerResolver(swagger, auths, location);
        Object cache;
        try {
            Field cacheField = SwaggerResolver.class.getDeclaredField("cache");
            cacheField.setAccessible(true);
            cache = cacheField.get(resolver);
        } catch (ReflectiveOperationException | RuntimeException uncheckable) {
            throw checks.uncheckable(uncheckable);
        }
        checks.checkReferencedDocuments(cache, REFERENCED_DOCUMENTS_FIELD, BUILT_REFERENCES_FIELD);
        return resolver;
    }

    private SwaggerParseResult readResult(SwaggerDeserializationResult read, List<AuthorizationValue> auth, ParseOptions options) {
        SwaggerParseResult result = convert(read);
        if (result != null && result.getOpenAPI() != null && options != null) {
            checks.resolveFully(result, options);
            if (options.isFlatten()) {
                try {
                    SwaggerParseResult flattened = new OpenAPIV3Parser().readContents(Yaml.pretty(result.getOpenAPI()), auth, options);
                    result.setOpenAPI(flattened.getOpenAPI());
                    if (result.getMessages() != null) {
                        result.getMessages().addAll(flattened.getMessages());
                        result.messages(result.getMessages().stream().distinct().collect(Collectors.toList()));
                    } else {
                        result.messages(flattened.getMessages());
                    }
                } catch (Exception unflattened) {
                    // as swagger-parser, which keeps the spec as it was
                }
            }
        }
        return result;
    }

    private static final class CheckedSwagger20Parser extends Swagger20Parser {
        private final CheckedOpenAPIV3Parser checks;

        private CheckedSwagger20Parser(CheckedOpenAPIV3Parser checks) {
            this.checks = checks;
        }

        @Override
        protected JsonNode deserializeYaml(String data, SwaggerDeserializationResult result) throws IOException {
            // the spec document, counted once however many of these readers read it
            checks.checkDocument(data);
            return super.deserializeYaml(data, result);
        }
    }
}
