package org.mockserver.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Finds what in an expectation reaches something on the server that namespaces do not isolate: a file, the classpath,
 * a schema or specification document, a class or WASM module, a callback client, a named counter, another
 * expectation's Velocity template, or the objects a JavaScript template's host access reaches. A caller bound to
 * namespaces could otherwise read the server's files (its keys and persisted expectations among them), run and read
 * other namespaces' templates, or use up their limits. Velocity
 * macros and the template tools are not checked here: while a mapping is set the engine keeps each macro to the
 * template that defines it, and every template's tools refuse to read files and URLs when it renders.
 * <p>
 * Every key and string is checked, whatever field holds it, so the same construct in a request matcher, an action, a
 * step or an after action is found alike. Keys and type values are compared ignoring case, as the deserializer reads
 * them, so the request body can be checked before it is deserialized. It may refuse plain text that only looks like
 * one of these, which errs on the side of refusing.
 */
final class ServerResourceUse {

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final Set<String> OBJECT_CALLBACK_FIELDS = Set.of("httpresponseobjectcallback", "httpforwardobjectcallback", "httpobjectcallback");
    // #parse and #include load a template from the engine's repository, which holds every expectation's templates, and
    // #evaluate renders text the template builds, such as a #parse
    private static final Pattern VELOCITY_REPOSITORY_DIRECTIVE = Pattern.compile("#\\{?\\s*(parse|include|evaluate)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SCHEMA_FIELD = Pattern.compile("(?i).*schema");
    private static final Pattern XML_EXTERNAL = Pattern.compile("(?i)schemaLocation|<!\\s*(DOCTYPE|ENTITY)");
    private static final Pattern REFERENCE_FIELD = Pattern.compile("(?i)\\$(dynamic|recursive)?ref");
    private static final Pattern JSON_SCHEMA_META_SCHEMA = Pattern.compile("(?i)https?://json-schema\\.org/[^#]*#?");

    private ServerResourceUse() {
    }

    /**
     * @param json                        an expectation as {@link org.mockserver.serialization.ExpectationSerializer}
     *                                    writes it, or a request body before it is deserialized
     * @param velocityClassLoadingAllowed whether velocityDisallowClassLoading is false, so a Velocity template can load
     *                                    any class
     * @return what reaches a shared server resource, for the refusal, or null when nothing does
     */
    static String of(String json, boolean velocityClassLoadingAllowed) {
        try {
            return inTree(OBJECT_MAPPER.readTree(json), velocityClassLoadingAllowed);
        } catch (Exception unreadable) {
            // what cannot be inspected cannot be shown not to read a server file
            return "a field that could not be inspected";
        }
    }

    private static String inTree(JsonNode node, boolean velocityClassLoadingAllowed) {
        if (node == null) {
            return null;
        }
        if (node.isTextual()) {
            return inText(node.textValue());
        }
        if (node.isObject()) {
            String found = inObject(node);
            if (found != null) {
                return found;
            }
            for (Iterator<Map.Entry<String, JsonNode>> fields = node.fields(); fields.hasNext(); ) {
                Map.Entry<String, JsonNode> field = fields.next();
                found = inText(field.getKey());
                if (found == null) {
                    found = inField(field.getKey().toLowerCase(Locale.ROOT), field.getValue(), velocityClassLoadingAllowed);
                }
                if (found == null) {
                    found = inTree(field.getValue(), velocityClassLoadingAllowed);
                }
                if (found != null) {
                    return found;
                }
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                String found = inTree(element, velocityClassLoadingAllowed);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static String inObject(JsonNode node) {
        for (Iterator<Map.Entry<String, JsonNode>> fields = node.fields(); fields.hasNext(); ) {
            Map.Entry<String, JsonNode> field = fields.next();
            if ("type".equalsIgnoreCase(field.getKey())) {
                String type = field.getValue().asText("");
                if ("FILE".equalsIgnoreCase(type)) {
                    return "a FILE body, which reads a server file";
                }
                if ("WASM".equalsIgnoreCase(type)) {
                    return "a WASM body, which runs a module every namespace shares";
                }
            }
        }
        return null;
    }

    /**
     * @param key the field name in lower case
     */
    private static String inField(String key, JsonNode value, boolean velocityClassLoadingAllowed) {
        if (value == null || value.isNull()) {
            return null;
        }
        if ("templatefile".equals(key)) {
            return "templateFile, which reads a server file";
        }
        if ("specurlorpayload".equals(key)) {
            return "an OpenAPI specUrlOrPayload, which can read a server file or URL";
        }
        if ("callbackclass".equals(key)) {
            return "a class callback, which runs a class from the server's classpath";
        }
        if (OBJECT_CALLBACK_FIELDS.contains(key)) {
            return "an object callback, whose callback client every namespace shares";
        }
        if ("quotaname".equals(key)) {
            return "a named quota (quotaName), whose counter every namespace shares";
        }
        if ("ratelimit".equals(key) && value.isObject() && hasNonNullIgnoringCase(value, "name")) {
            return "a named rate limit (rateLimit.name), whose counter every namespace shares";
        }
        if ("templatetype".equals(key) && "JAVASCRIPT".equalsIgnoreCase(value.asText(""))) {
            return "a JavaScript template, whose host access reaches the internals of the template helpers, the faker's file loading among them";
        }
        if (velocityClassLoadingAllowed && "templatetype".equals(key) && "VELOCITY".equalsIgnoreCase(value.asText(""))) {
            return "a Velocity template, which can load any class while velocityDisallowClassLoading is false";
        }
        if (REFERENCE_FIELD.matcher(key).matches() && !(value.isTextual() && value.textValue().trim().startsWith("#"))) {
            return "a schema reference to another document";
        }
        if ("$schema".equals(key)) {
            return value.isTextual() && JSON_SCHEMA_META_SCHEMA.matcher(value.textValue().trim()).matches() ? null : "a $schema that is not a json-schema.org meta-schema";
        }
        if (SCHEMA_FIELD.matcher(key).matches() && value.isTextual()) {
            return inSchemaText(value.textValue(), velocityClassLoadingAllowed);
        }
        return null;
    }

    private static boolean hasNonNullIgnoringCase(JsonNode object, String name) {
        for (Iterator<Map.Entry<String, JsonNode>> fields = object.fields(); fields.hasNext(); ) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (name.equalsIgnoreCase(field.getKey()) && !field.getValue().isNull()) {
                return true;
            }
        }
        return false;
    }

    private static String inSchemaText(String schema, boolean velocityClassLoadingAllowed) {
        String trimmed = schema.trim();
        // only a schema given inline is allowed: the JSON and XML schema validators read other text, such as one
        // ending in .json or .xsd, as a file path
        if (!trimmed.isEmpty() && !trimmed.startsWith("{") && !trimmed.startsWith("<")) {
            return "a schema that is not given inline, such as a schema file reference";
        }
        if (XML_EXTERNAL.matcher(trimmed).find()) {
            return "an XML schema that loads another document";
        }
        if (trimmed.startsWith("{")) {
            try {
                return inTree(OBJECT_MAPPER.readTree(trimmed), velocityClassLoadingAllowed);
            } catch (Exception notJson) {
                return null;
            }
        }
        return null;
    }

    private static String inText(String text) {
        if (text.indexOf('#') >= 0) {
            java.util.regex.Matcher directive = VELOCITY_REPOSITORY_DIRECTIVE.matcher(text);
            if (directive.find()) {
                return "evaluate".equalsIgnoreCase(directive.group(1))
                    ? "a Velocity #evaluate, which can build a #parse or #include"
                    : "a Velocity #parse or #include, which can load another expectation's template";
            }
        }
        return null;
    }
}
