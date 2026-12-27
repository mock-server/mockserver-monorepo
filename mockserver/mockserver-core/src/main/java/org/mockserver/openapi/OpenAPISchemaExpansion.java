package org.mockserver.openapi;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationConfig;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.BeanSerializerModifier;
import com.fasterxml.jackson.databind.ser.ContextualSerializer;
import com.fasterxml.jackson.databind.ser.ResolvableSerializer;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import com.fasterxml.jackson.databind.type.ArrayType;
import com.fasterxml.jackson.databind.type.CollectionLikeType;
import com.fasterxml.jackson.databind.type.CollectionType;
import com.fasterxml.jackson.databind.type.MapLikeType;
import com.fasterxml.jackson.databind.type.MapType;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import org.apache.commons.lang3.tuple.Pair;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.serializers.schema.AbstractSchemaSerializer;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Measures, once per parsed spec, how many characters of schema text its request matchers write, and refuses a spec
 * over its limit. The limit is a multiple of the spec's own size, or a fixed minimum if that is more; it also caps
 * each schema validation writes.
 *
 * <p>Each distinct schema, collection, map and JSON value is written once, with the ones it contains as empty
 * placeholders, and full sizes are worked out from those pieces. The spec's own size counts each piece once, and a
 * string that several pieces share once, so sharing never raises the limit; it is also no more than
 * {@link #DOCUMENT_VERBOSITY} times the characters of the documents read. The pieces are written within the
 * limit, so measuring takes time and memory in proportion to the spec.</p>
 */
final class OpenAPISchemaExpansion {

    private static final String MULTIPART_FORM_DATA = "multipart/form-data";
    // set only while a piece is written: an attribute on the shared mapper's writer would be kept by its cached serializers
    private static final ThreadLocal<ShallowWrite> SHALLOW_WRITE = new ThreadLocal<>();
    // shorter strings are counted towards the spec's size wherever they are written
    private static final int SHARED_STRING_LENGTH = 8;
    // schemas pretty-printed as JSON take more characters than the YAML or JSON they were read from
    static final long DOCUMENT_VERBOSITY = 4L;
    private static final ObjectMapper TREE_MAPPER = ObjectMapperFactory.buildObjectMapperWithOnlyConfigurationDefaults();
    private static final ObjectWriter PRETTY_WRITER = TREE_MAPPER.writerWithDefaultPrettyPrinter();
    private static final ObjectMapper MEASURING_MAPPER = measuringMapper();

    private final OpenAPIExpansionLimits limits;
    private final Map<Object, Node> nodes = new IdentityHashMap<>();
    private final Map<String, Boolean> strings = new IdentityHashMap<>();
    private final Map<Schema<?>, Boolean> operationSchemas = new IdentityHashMap<>();
    private long specCharacters;
    private long measuredCharacters;
    private long ownCharacterCap = Long.MAX_VALUE;

    private static final class Node {
        private final Object value;
        private final List<Object> children = new ArrayList<>();
        private final List<Integer> depths = new ArrayList<>();
        private long ownCharacters;
        private long ownNewlines;
        private long characters;
        private long newlines;
        private int state;

        private Node(Object value) {
            this.value = value;
        }
    }

    /**
     * @param limit                  the most characters the spec's request matchers may write together, and
     *                               validation may write for any one schema
     * @param matcherCharacters      the characters its request matchers write together
     * @param specCharacters         its own size, the base of its limit
     * @param schemasTooLargeToWrite its operations' schemas that would each take more than the limit to write out
     */
    record Measured(long limit, long matcherCharacters, long specCharacters, Set<Schema<?>> schemasTooLargeToWrite) {
    }

    OpenAPISchemaExpansion() {
        this(OpenAPIExpansionLimits.defaults());
    }

    OpenAPISchemaExpansion(OpenAPIExpansionLimits limits) {
        this.limits = limits;
    }

    /**
     * @throws IllegalArgumentException when its request matchers would write more than the limit, its schemas would
     *                                  write more than the limit to measure, or they cannot be measured
     */
    static Measured check(OpenAPI openAPI, OpenAPIExpansionLimits limits, long documentCharacters) {
        OpenAPISchemaExpansion expansion = new OpenAPISchemaExpansion(limits);
        if (documentCharacters > 0) {
            expansion.ownCharacterCap = multiply(DOCUMENT_VERBOSITY, documentCharacters);
        }
        long written;
        try {
            written = expansion.writtenCharacters(openAPI);
        } catch (SchemasTooLarge tooLarge) {
            throw expansion.schemasTooLarge();
        } catch (RuntimeException | StackOverflowError unmeasurable) {
            throw new IllegalArgumentException("the size of its schemas, written out in full, could not be measured", unmeasurable);
        }
        long limit = expansion.limit();
        if (expansion.measuredCharacters > limit) {
            throw expansion.schemasTooLarge();
        }
        if (written > limit) {
            throw new IllegalArgumentException("its request matchers would write out more than " + limit + " characters, " + limits.describe("maxOpenAPISchemaGrowth", limits.schemaGrowth(), expansion.ownCharacters()));
        }
        Set<Schema<?>> tooLarge = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Schema<?> schema : expansion.operationSchemas.keySet()) {
            if (expansion.characters(schema) > limit) {
                tooLarge.add(schema);
            }
        }
        return new Measured(limit, written, expansion.ownCharacters(), tooLarge.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(tooLarge));
    }

    /**
     * @return the spec's own size: its schemas written out once each, but no more than a few times the characters of
     * the documents read, which a YAML alias, written out in full wherever it is used, does not raise
     */
    private long ownCharacters() {
        return Math.min(specCharacters, ownCharacterCap);
    }

    private long limit() {
        return limits.limit(ownCharacters(), limits.schemaGrowth());
    }

    private IllegalArgumentException schemasTooLarge() {
        return new IllegalArgumentException("its schemas would write out more than " + limit() + " characters, " + limits.describe("maxOpenAPISchemaGrowth", limits.schemaGrowth(), ownCharacters()));
    }

    long writtenCharacters(OpenAPI openAPI) {
        long total = 0;
        for (Map<String, PathItem> pathItems : pathItemMaps(openAPI)) {
            for (PathItem pathItem : pathItems.values()) {
                if (pathItem == null) {
                    continue;
                }
                for (Pair<String, Operation> methodOperation : OpenAPIParser.mapOperations(pathItem)) {
                    total = add(total, operationCharacters(pathItem, methodOperation.getValue()));
                }
            }
        }
        return total;
    }

    private static List<Map<String, PathItem>> pathItemMaps(OpenAPI openAPI) {
        List<Map<String, PathItem>> pathItemMaps = new ArrayList<>();
        if (openAPI.getPaths() != null) {
            pathItemMaps.add(openAPI.getPaths());
        }
        if (openAPI.getWebhooks() != null) {
            pathItemMaps.add(openAPI.getWebhooks());
        }
        return pathItemMaps;
    }

    private long operationCharacters(PathItem pathItem, Operation operation) {
        long parameters = add(parameterCharacters(pathItem.getParameters()), parameterCharacters(operation.getParameters()));
        Map<String, MediaType> content = operation.getRequestBody() != null ? operation.getRequestBody().getContent() : null;
        long total = parameters;
        if (content != null && !content.isEmpty()) {
            total = multiply(parameters, content.size());
            for (Map.Entry<String, MediaType> entry : content.entrySet()) {
                long body = mediaTypeCharacters(entry.getValue());
                if (!MULTIPART_FORM_DATA.equals(entry.getKey())) {
                    total = add(total, body);
                }
            }
        }
        if (operation.getResponses() != null) {
            for (ApiResponse response : operation.getResponses().values()) {
                if (response == null) {
                    continue;
                }
                if (response.getContent() != null) {
                    for (MediaType mediaType : response.getContent().values()) {
                        mediaTypeCharacters(mediaType);
                    }
                }
                if (response.getHeaders() != null) {
                    for (Header header : response.getHeaders().values()) {
                        if (header != null && header.getSchema() != null) {
                            operationSchemaCharacters(header.getSchema());
                        }
                    }
                }
            }
        }
        return total;
    }

    private long parameterCharacters(Collection<Parameter> parameters) {
        long total = 0;
        if (parameters != null) {
            for (Parameter parameter : parameters) {
                Schema<?> schema = parameter != null ? parameterSchema(parameter) : null;
                if (schema != null) {
                    total = add(total, operationSchemaCharacters(schema));
                }
            }
        }
        return total;
    }

    /**
     * The schema request matching writes for a parameter: its schema, or the schema of its first content entry.
     */
    static Schema<?> parameterSchema(Parameter parameter) {
        if (parameter.getSchema() != null) {
            return parameter.getSchema();
        }
        if (parameter.getContent() != null) {
            for (MediaType mediaType : parameter.getContent().values()) {
                return mediaType != null ? mediaType.getSchema() : null;
            }
        }
        return null;
    }

    private long mediaTypeCharacters(MediaType mediaType) {
        return mediaType != null && mediaType.getSchema() != null ? operationSchemaCharacters(mediaType.getSchema()) : 0;
    }

    private long operationSchemaCharacters(Schema<?> schema) {
        operationSchemas.put(schema, Boolean.TRUE);
        return characters(schema);
    }

    /**
     * The characters {@code value} takes written out in full, worked out without writing it: each piece's own
     * characters, plus its children's, plus the indentation each child's lines gain from where it is written.
     */
    long characters(Object value) {
        Node root = node(value);
        if (root.state == 2) {
            return root.characters;
        }
        Deque<Node> stack = new ArrayDeque<>();
        Deque<Integer> nextChild = new ArrayDeque<>();
        root.state = 1;
        stack.push(root);
        nextChild.push(0);
        while (!stack.isEmpty()) {
            Node current = stack.peek();
            int next = nextChild.pop();
            if (next < current.children.size()) {
                nextChild.push(next + 1);
                Node child = node(current.children.get(next));
                if (child.state == 1) {
                    throw new IllegalStateException("schema contains itself");
                }
                if (child.state == 0) {
                    child.state = 1;
                    stack.push(child);
                    nextChild.push(0);
                }
            } else {
                long characters = current.ownCharacters;
                long newlines = current.ownNewlines;
                for (int i = 0; i < current.children.size(); i++) {
                    Node child = nodes.get(current.children.get(i));
                    characters = add(characters, add(child.characters, multiply(multiply(2, current.depths.get(i)), child.newlines)));
                    newlines = add(newlines, child.newlines);
                }
                current.characters = characters;
                current.newlines = newlines;
                current.state = 2;
                stack.pop();
            }
        }
        return root.characters;
    }

    private Node node(Object value) {
        Node node = nodes.get(value);
        if (node == null) {
            node = new Node(value);
            nodes.put(value, node);
            writeShallow(node);
        }
        return node;
    }

    /**
     * Writes the piece as the request matcher writes it, with every schema, collection, map and JSON value it contains
     * written as an empty placeholder, recording each one and how many objects it is nested in.
     */
    private void writeShallow(Node node) {
        ShallowWrite shallowWrite = new ShallowWrite(node, strings);
        PieceWriter piece = new PieceWriter(shallowWrite);
        ShallowWrite outer = SHALLOW_WRITE.get();
        SHALLOW_WRITE.set(shallowWrite);
        try {
            MEASURING_MAPPER.writeValue(piece, node.value);
        } catch (IOException | RuntimeException failure) {
            if (piece.tooLarge) {
                throw new SchemasTooLarge();
            }
            throw failure instanceof RuntimeException ? (RuntimeException) failure : new IllegalStateException(failure);
        } finally {
            if (outer != null) {
                SHALLOW_WRITE.set(outer);
            } else {
                SHALLOW_WRITE.remove();
            }
        }
        try {
            JsonNode tree = TREE_MAPPER.readTree(piece.toString());
            if (tree == null) {
                throw new IllegalStateException("schema is not written as JSON");
            }
            normalise(tree);
            String written = PRETTY_WRITER.writeValueAsString(tree);
            long newlines = 0;
            for (int i = 0; i < written.length(); i++) {
                if (written.charAt(i) == '\n') {
                    newlines++;
                }
            }
            // each placeholder was written as "{ }" or "[ ]"
            node.ownCharacters = Math.max(0, written.length() - 3L * node.children.size());
            node.ownNewlines = newlines;
        } catch (IOException ioException) {
            throw new IllegalStateException(ioException);
        }
        specCharacters = add(specCharacters, Math.max(0, node.ownCharacters - shallowWrite.repeatedCharacters));
        measuredCharacters = add(measuredCharacters, node.ownCharacters);
        if (measuredCharacters > limit()) {
            throw new SchemasTooLarge();
        }
    }

    private static void normalise(JsonNode tree) {
        Deque<JsonNode> pending = new ArrayDeque<>();
        pending.push(tree);
        while (!pending.isEmpty()) {
            JsonNode current = pending.pop();
            AbstractSchemaSerializer.normalise(current);
            for (JsonNode child : current) {
                if (child.isContainerNode()) {
                    pending.push(child);
                }
            }
        }
    }

    private static final class ShallowWrite {
        private final Node node;
        private final Map<String, Boolean> strings;
        private boolean started;
        private long repeatedCharacters;

        private ShallowWrite(Node node, Map<String, Boolean> strings) {
            this.node = node;
            this.strings = strings;
        }

        private void string(String value) {
            if (value != null && value.length() >= SHARED_STRING_LENGTH && strings.put(value, Boolean.TRUE) != null) {
                repeatedCharacters = add(repeatedCharacters, value.length() + 2L);
            }
        }

        private boolean writesWhole(Object value) {
            if (value == node.value && !started) {
                started = true;
                return true;
            }
            return false;
        }

        private void placeholder(Object value, boolean array, JsonGenerator generator) throws IOException {
            int objects = 0;
            for (JsonStreamContext context = generator.getOutputContext(); context != null; context = context.getParent()) {
                if (context.inObject()) {
                    objects++;
                }
            }
            node.children.add(value);
            node.depths.add(objects);
            if (array) {
                generator.writeStartArray();
                generator.writeEndArray();
            } else {
                generator.writeStartObject();
                generator.writeEndObject();
            }
        }
    }

    /**
     * Collects one piece, refusing to go past what the spec's limit allows once the piece's new characters count.
     */
    private final class PieceWriter extends Writer {
        private final StringBuilder buffer = new StringBuilder();
        private final ShallowWrite shallowWrite;
        private boolean tooLarge;

        private PieceWriter(ShallowWrite shallowWrite) {
            this.shallowWrite = shallowWrite;
        }

        private void ensureCapacity(int length) {
            long written = buffer.length() + (long) length;
            long newCharacters = Math.max(0, written - shallowWrite.repeatedCharacters);
            if (add(measuredCharacters, written) > limits.limit(Math.min(add(specCharacters, newCharacters), ownCharacterCap), limits.schemaGrowth())) {
                tooLarge = true;
                throw new SchemasTooLarge();
            }
        }

        @Override
        public void write(char[] characters, int offset, int length) {
            ensureCapacity(length);
            buffer.append(characters, offset, length);
        }

        @Override
        public void write(String string, int offset, int length) {
            ensureCapacity(length);
            buffer.append(string, offset, offset + length);
        }

        @Override
        public void write(int character) {
            ensureCapacity(1);
            buffer.append((char) character);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }

        @Override
        public String toString() {
            return buffer.toString();
        }
    }

    private static final class SchemasTooLarge extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private SchemasTooLarge() {
            super(null, null, false, false);
        }
    }

    private static ObjectMapper measuringMapper() {
        ObjectMapper mapper = ObjectMapperFactory.buildObjectMapperWithOnlyConfigurationDefaults();
        SimpleModule module = new SimpleModule();
        module.setSerializerModifier(new BeanSerializerModifier() {
            @Override
            public JsonSerializer<?> modifySerializer(SerializationConfig config, BeanDescription beanDescription, JsonSerializer<?> serializer) {
                return Schema.class.isAssignableFrom(beanDescription.getBeanClass()) ? new ShallowSerializer(serializer, false) : serializer;
            }

            @Override
            public JsonSerializer<?> modifyCollectionSerializer(SerializationConfig config, CollectionType valueType, BeanDescription beanDescription, JsonSerializer<?> serializer) {
                return new ShallowSerializer(serializer, true);
            }

            @Override
            public JsonSerializer<?> modifyCollectionLikeSerializer(SerializationConfig config, CollectionLikeType valueType, BeanDescription beanDescription, JsonSerializer<?> serializer) {
                return new ShallowSerializer(serializer, true);
            }

            @Override
            public JsonSerializer<?> modifyArraySerializer(SerializationConfig config, ArrayType valueType, BeanDescription beanDescription, JsonSerializer<?> serializer) {
                return new ShallowSerializer(serializer, true);
            }

            @Override
            public JsonSerializer<?> modifyMapSerializer(SerializationConfig config, MapType valueType, BeanDescription beanDescription, JsonSerializer<?> serializer) {
                return new ShallowSerializer(serializer, false);
            }

            @Override
            public JsonSerializer<?> modifyMapLikeSerializer(SerializationConfig config, MapLikeType valueType, BeanDescription beanDescription, JsonSerializer<?> serializer) {
                return new ShallowSerializer(serializer, false);
            }
        });
        module.addSerializer(String.class, new CountedStringSerializer());
        module.addKeySerializer(String.class, new CountedKeySerializer());
        module.addSerializer(JsonNode.class, new ShallowJsonNodeSerializer());
        mapper.registerModule(module);
        return mapper;
    }

    private static final class CountedStringSerializer extends StdSerializer<String> {
        private static final long serialVersionUID = 1L;

        private CountedStringSerializer() {
            super(String.class);
        }

        @Override
        public boolean isEmpty(SerializerProvider provider, String value) {
            return value == null || value.isEmpty();
        }

        @Override
        public void serialize(String value, JsonGenerator generator, SerializerProvider provider) throws IOException {
            ShallowWrite shallowWrite = SHALLOW_WRITE.get();
            if (shallowWrite != null) {
                shallowWrite.string(value);
            }
            generator.writeString(value);
        }
    }

    private static final class CountedKeySerializer extends StdSerializer<Object> {
        private static final long serialVersionUID = 1L;

        private CountedKeySerializer() {
            super(Object.class);
        }

        @Override
        public void serialize(Object value, JsonGenerator generator, SerializerProvider provider) throws IOException {
            String key = String.valueOf(value);
            ShallowWrite shallowWrite = SHALLOW_WRITE.get();
            if (shallowWrite != null) {
                shallowWrite.string(key);
            }
            generator.writeFieldName(key);
        }
    }

    /**
     * A JSON value is one piece, written in full, as the values it holds are never shared.
     */
    private static final class ShallowJsonNodeSerializer extends StdSerializer<JsonNode> {
        private static final long serialVersionUID = 1L;

        private ShallowJsonNodeSerializer() {
            super(JsonNode.class);
        }

        @Override
        public boolean isEmpty(SerializerProvider provider, JsonNode value) {
            return value.isEmpty(provider);
        }

        @Override
        public void serialize(JsonNode value, JsonGenerator generator, SerializerProvider provider) throws IOException {
            ShallowWrite shallowWrite = SHALLOW_WRITE.get();
            if (shallowWrite == null || !value.isContainerNode() || shallowWrite.writesWhole(value)) {
                value.serialize(generator, provider);
            } else {
                shallowWrite.placeholder(value, value.isArray(), generator);
            }
        }
    }

    private static final class ShallowSerializer extends JsonSerializer<Object> implements ContextualSerializer, ResolvableSerializer {
        private final JsonSerializer<Object> delegate;
        private final boolean array;

        @SuppressWarnings("unchecked")
        private ShallowSerializer(JsonSerializer<?> delegate, boolean array) {
            this.delegate = (JsonSerializer<Object>) delegate;
            this.array = array;
        }

        @Override
        public void serialize(Object value, JsonGenerator generator, SerializerProvider provider) throws IOException {
            ShallowWrite shallowWrite = SHALLOW_WRITE.get();
            if (shallowWrite == null) {
                delegate.serialize(value, generator, provider);
            } else if (shallowWrite.writesWhole(value)) {
                if (value instanceof Collection<?> collection) {
                    generator.writeStartArray(value, collection.size());
                    for (Object element : collection) {
                        provider.defaultSerializeValue(element, generator);
                    }
                    generator.writeEndArray();
                } else if (value instanceof Object[] elements) {
                    generator.writeStartArray(value, elements.length);
                    for (Object element : elements) {
                        provider.defaultSerializeValue(element, generator);
                    }
                    generator.writeEndArray();
                } else {
                    delegate.serialize(value, generator, provider);
                }
            } else {
                shallowWrite.placeholder(value, array, generator);
            }
        }

        @Override
        public boolean isEmpty(SerializerProvider provider, Object value) {
            return delegate.isEmpty(provider, value);
        }

        @Override
        public void resolve(SerializerProvider provider) throws JsonMappingException {
            if (delegate instanceof ResolvableSerializer) {
                ((ResolvableSerializer) delegate).resolve(provider);
            }
        }

        @Override
        public JsonSerializer<?> createContextual(SerializerProvider provider, BeanProperty property) throws JsonMappingException {
            JsonSerializer<?> contextual = delegate instanceof ContextualSerializer ? ((ContextualSerializer) delegate).createContextual(provider, property) : delegate;
            if (array && property != null && "types".equals(property.getName())) {
                // normalising a schema reads its types, so they are written in place
                return new InlineStringsSerializer(contextual);
            }
            return contextual == delegate ? this : new ShallowSerializer(contextual, array);
        }
    }

    private static final class InlineStringsSerializer extends JsonSerializer<Object> {
        private final JsonSerializer<Object> delegate;

        @SuppressWarnings("unchecked")
        private InlineStringsSerializer(JsonSerializer<?> delegate) {
            this.delegate = (JsonSerializer<Object>) delegate;
        }

        @Override
        public void serialize(Object value, JsonGenerator generator, SerializerProvider provider) throws IOException {
            ShallowWrite shallowWrite = SHALLOW_WRITE.get();
            if (shallowWrite != null && value instanceof Collection<?> collection) {
                for (Object element : collection) {
                    if (element instanceof String string) {
                        shallowWrite.string(string);
                    }
                }
            }
            delegate.serialize(value, generator, provider);
        }

        @Override
        public boolean isEmpty(SerializerProvider provider, Object value) {
            return delegate.isEmpty(provider, value);
        }
    }

    static long add(long a, long b) {
        long sum = a + b;
        return ((a ^ sum) & (b ^ sum)) < 0 ? Long.MAX_VALUE : sum;
    }

    static long multiply(long a, long b) {
        long high = Math.multiplyHigh(a, b);
        long low = a * b;
        return (high == 0 && low >= 0) || (high == -1 && low < 0) ? low : Long.MAX_VALUE;
    }
}
