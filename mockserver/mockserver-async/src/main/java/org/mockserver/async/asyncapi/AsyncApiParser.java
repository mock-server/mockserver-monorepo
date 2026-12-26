package org.mockserver.async.asyncapi;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.mockserver.async.ReportedText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Parses an AsyncAPI 2.x or 3.x document (JSON or YAML) into an {@link AsyncApiSpec}.
 * <p>
 * Supported structures:
 * <ul>
 *     <li>AsyncAPI 2.x: {@code channels.<name>.publish|subscribe.message.payload} (schema)
 *         and {@code channels.<name>.publish|subscribe.message.payload.example} or
 *         {@code channels.<name>.publish|subscribe.message.examples[].payload}</li>
 *     <li>AsyncAPI 3.x: {@code channels.<name>.messages.<msgName>.payload} (schema)
 *         and {@code channels.<name>.messages.<msgName>.examples[].payload} or
 *         {@code components.messages.<msgName>.examples[].payload}</li>
 * </ul>
 * Local {@code $ref}s ({@code #/...}) to channels, messages, payloads and nested schemas are resolved, following
 * chains of up to {@link #MAX_REF_HOPS} references. A payload schema that refers to other parts of the document is
 * returned self-contained: the parts it refers to are grafted onto a copy of it at their original paths, so the
 * example generator and the schema validator resolve the same references without the whole document.
 * A document with more than {@link #MAX_CHANNELS} channels or {@link #MAX_MESSAGES} messages, a local {@code $ref} with
 * more than {@link #MAX_REF_POINTER_SEGMENTS} path segments (or a {@code correlationId} location with as many, or
 * longer than {@link #MAX_CORRELATION_ID_LOCATION_LENGTH}), or payload schemas whose references need more than
 * {@link #MAX_REFERENCED_SCHEMA_SIZE} units of work or {@link #MAX_GRAFTED_CONTAINERS} new containers and entries to
 * resolve is refused with an {@link IllegalArgumentException} naming the limit.
 */
public class AsyncApiParser {

    private static final Logger LOG = LoggerFactory.getLogger(AsyncApiParser.class);
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(new YAMLFactory());

    /** Most channels one document may define; every channel is published on each scheduled cycle. */
    public static final int MAX_CHANNELS = 1_000;
    /** Most messages, across all channels, one document may define; each is published on each scheduled cycle. */
    public static final int MAX_MESSAGES = 5_000;
    /** Longest chain of {@code $ref}s followed to reach a definition. */
    public static final int MAX_REF_HOPS = 32;
    /** Most path segments in one local {@code $ref}, or in one {@code correlationId} location. */
    public static final int MAX_REF_POINTER_SEGMENTS = 64;
    /** Longest {@code correlationId} location, in characters; it is walked into every message published. */
    public static final int MAX_CORRELATION_ID_LOCATION_LENGTH = 1_000;
    /**
     * Most work one document's payload schemas may need to make them self-contained. Scanning a referenced definition
     * costs one unit per JSON value plus one per character of each key and string; grafting a definition into a
     * payload costs that size again, plus one unit per path segment walked or container created.
     */
    public static final long MAX_REFERENCED_SCHEMA_SIZE = 20_000_000;
    /**
     * Most containers and entries one document's payload schemas may need created to make them self-contained: a copy
     * of each payload that refers into the document and each of its entries, each object on the way to a definition
     * grafted onto it, and each entry that holds a grafted object or definition. The grafted definitions themselves are
     * shared, not copied, so these are what the parse adds to the heap: at most about 20 MB in all.
     */
    public static final int MAX_GRAFTED_CONTAINERS = 100_000;

    // document sections a payload schema may refer into; none is a JSON Schema keyword, so grafting one changes no validation
    /** Most distinct unresolvable {@code $ref}s logged for one document; the rest are counted in one line. */
    static final int MAX_LOGGED_REF_WARNINGS = 10;
    /** Longest spec text, such as a {@code $ref} or a parse error, put into a log line. */
    static final int MAX_LOGGED_TEXT_LENGTH = 100;
    private static final Set<String> GRAFTABLE_SECTIONS = Set.of("components", "channels", "operations", "servers");

    private final Consumer<String> refWarnings;

    public AsyncApiParser() {
        this(LOG::warn);
    }

    /** A parser that reports unresolvable {@code $ref}s to {@code refWarnings} instead of the log (used by tests). */
    AsyncApiParser(Consumer<String> refWarnings) {
        this.refWarnings = refWarnings;
    }

    /**
     * Parse an AsyncAPI document from a string (auto-detects JSON vs YAML).
     */
    public AsyncApiSpec parse(String document) throws IOException {
        if (document == null || document.isBlank()) {
            throw new IllegalArgumentException("AsyncAPI document must not be null or blank");
        }
        String trimmed = document.trim();
        ObjectMapper mapper = trimmed.startsWith("{") ? JSON_MAPPER : YAML_MAPPER;
        JsonNode root = mapper.readTree(trimmed);
        return parseRoot(root);
    }

    private AsyncApiSpec parseRoot(JsonNode root) {
        String version = textOrNull(root, "asyncapi");
        String title = null;
        JsonNode info = root.get("info");
        if (info != null) {
            title = textOrNull(info, "title");
        }

        JsonNode channelsNode = root.get("channels");
        if (channelsNode != null && channelsNode.size() > MAX_CHANNELS) {
            throw new IllegalArgumentException("AsyncAPI document defines " + channelsNode.size() + " channels, more than the limit of "
                + MAX_CHANNELS + " (AsyncApiParser.MAX_CHANNELS); split it into smaller documents");
        }

        // messages are counted before each channel's messages are parsed, so an oversized document is refused first
        ParseState state = new ParseState(root, refWarnings);
        List<AsyncApiChannel> channels;
        if (version != null && version.startsWith("3")) {
            channels = parseV3Channels(root, state);
        } else {
            // Default to 2.x parsing
            channels = parseV2Channels(root, state);
        }

        state.logUnloggedRefWarnings();
        return new AsyncApiSpec(version, title, channels);
    }

    private static final class ParseState {
        private final JsonNode root;
        private int messages;
        private long referencedSchemaSize;
        private int graftedContainers;
        // many messages often share one payload schema; it is made self-contained once
        private final Map<JsonNode, JsonNode> selfContained = new IdentityHashMap<>();
        // each referenced definition is scanned once per parse, however many payloads reach it
        private final Map<String, Optional<Target>> targets = new HashMap<>();

        // each unresolvable $ref is logged once, and only the first MAX_LOGGED_REF_WARNINGS of them
        private final Set<String> warnedRefs = new HashSet<>();
        private int unloggedRefWarnings;

        private final Consumer<String> warnings;

        private ParseState(JsonNode root, Consumer<String> warnings) {
            this.root = root;
            this.warnings = warnings;
        }

        void warnUnresolved(String refPath, String reason) {
            if (!warnedRefs.add(refPath)) {
                return;
            }
            if (warnedRefs.size() <= MAX_LOGGED_REF_WARNINGS) {
                warnings.accept("Could not resolve $ref: " + ReportedText.cut(refPath, MAX_LOGGED_TEXT_LENGTH) + " " + reason);
            } else {
                unloggedRefWarnings++;
            }
        }

        void logUnloggedRefWarnings() {
            if (unloggedRefWarnings > 0) {
                warnings.accept("Could not resolve " + unloggedRefWarnings + " more $refs, not logged (AsyncApiParser.MAX_LOGGED_REF_WARNINGS)");
            }
        }

        void add(int count) {
            messages += count;
            if (messages > MAX_MESSAGES) {
                throw new IllegalArgumentException("AsyncAPI document defines more than " + MAX_MESSAGES
                    + " messages, the limit (AsyncApiParser.MAX_MESSAGES); split it into smaller documents");
            }
        }

        /**
         * {@code schema} made self-contained: when it holds local references, a shallow copy of it onto which every
         * definition it reaches, directly or through other definitions, is grafted at its original document path. The
         * grafted definitions are shared, not copied. {@code schema} itself is returned when it refers to nothing that
         * can be grafted.
         */
        JsonNode selfContained(JsonNode schema) {
            if (schema == null || !schema.isObject()) {
                return schema;
            }
            JsonNode known = selfContained.get(schema);
            if (known == null) {
                known = makeSelfContained(schema);
                selfContained.put(schema, known);
            }
            return known;
        }

        private JsonNode makeSelfContained(JsonNode schema) {
            ObjectNode copy = null;
            Set<JsonNode> created = Collections.newSetFromMap(new IdentityHashMap<>());
            Set<String> seenRefs = new HashSet<>();
            Deque<List<String>> pending = new ArrayDeque<>();
            // a payload is part of the document and is scanned once, so only the definitions it reaches are charged
            pending.push(scan(schema, false).refs);
            while (!pending.isEmpty()) {
                for (String refPath : pending.pop()) {
                    if (!seenRefs.add(refPath)) {
                        continue;
                    }
                    Target target = target(refPath);
                    if (target == null || schema.has(target.section)) {
                        continue;
                    }
                    if (copy == null) {
                        countGrafted(1 + schema.size());
                        copy = JSON_MAPPER.createObjectNode();
                        copy.setAll((ObjectNode) schema);
                    }
                    if (graft(copy, target.pointer, target.node, created)) {
                        charge(target.size);
                        pending.push(target.refs);
                    }
                }
            }
            return copy != null ? copy : schema;
        }

        private Target target(String refPath) {
            Optional<Target> known = targets.get(refPath);
            if (known == null) {
                known = Optional.ofNullable(findTarget(refPath));
                targets.put(refPath, known);
            }
            return known.orElse(null);
        }

        private Target findTarget(String refPath) {
            checkPointerSegments(refPath);
            JsonPointer pointer;
            try {
                pointer = JsonPointer.compile(refPath.substring(1));
            } catch (IllegalArgumentException e) {
                return null;
            }
            String section = pointer.getMatchingProperty();
            JsonNode node = root.at(pointer);
            if (node.isMissingNode() || !GRAFTABLE_SECTIONS.contains(section)) {
                return null;
            }
            Scan scan = scan(node, true);
            return new Target(pointer, section, node, scan.refs, scan.size);
        }

        /** The local references under {@code node}, in depth-first order, and its size in units of work. */
        private Scan scan(JsonNode node, boolean charged) {
            List<String> refs = new ArrayList<>();
            Set<JsonNode> scanned = Collections.newSetFromMap(new IdentityHashMap<>());
            Deque<JsonNode> pending = new ArrayDeque<>();
            pending.push(node);
            long size = 0;
            while (!pending.isEmpty()) {
                JsonNode current = pending.pop();
                if (current.isContainerNode() && !scanned.add(current)) {
                    continue;
                }
                long weight = 1;
                if (current.isTextual()) {
                    weight += current.textValue().length();
                } else if (current.isObject()) {
                    Iterator<String> names = current.fieldNames();
                    while (names.hasNext()) {
                        weight += names.next().length();
                    }
                    String refPath = localRef(current);
                    if (refPath != null) {
                        refs.add(refPath);
                    }
                }
                size += weight;
                if (charged) {
                    charge(weight);
                }
                if (current.isContainerNode()) {
                    current.forEach(pending::push);
                }
            }
            return new Scan(refs, size);
        }

        /**
         * Sets {@code target} at {@code pointer} in {@code copy}, creating the containers on the way. Returns false,
         * leaving {@code copy} as it is, when an ancestor of the target or the target's place is already taken by
         * something this graft did not create.
         */
        private boolean graft(ObjectNode copy, JsonPointer pointer, JsonNode target, Set<JsonNode> created) {
            ObjectNode current = copy;
            JsonPointer remaining = pointer;
            while (!remaining.tail().matches()) {
                charge(1);
                String segment = remaining.getMatchingProperty();
                JsonNode child = current.get(segment);
                if (child == null) {
                    charge(1);
                    // the container and the entry that holds it
                    countGrafted(2);
                    ObjectNode container = current.putObject(segment);
                    created.add(container);
                    current = container;
                } else if (created.contains(child)) {
                    current = (ObjectNode) child;
                } else {
                    // an ancestor of the target is grafted already, so the target is reachable already
                    return false;
                }
                remaining = remaining.tail();
            }
            charge(1);
            String last = remaining.getMatchingProperty();
            JsonNode existing = current.get(last);
            if (existing != null && !created.contains(existing)) {
                return false;
            }
            countGrafted(1);
            current.set(last, target);
            return true;
        }

        private void countGrafted(int count) {
            graftedContainers += count;
            if (graftedContainers > MAX_GRAFTED_CONTAINERS) {
                throw new IllegalArgumentException("AsyncAPI document's payload schemas need more than "
                    + MAX_GRAFTED_CONTAINERS + " new containers and entries to resolve their $refs, the limit"
                    + " (AsyncApiParser.MAX_GRAFTED_CONTAINERS); let messages share one payload schema, refer to"
                    + " definitions by shorter paths, or split the document into smaller documents");
            }
        }

        private void charge(long units) {
            referencedSchemaSize += units;
            if (referencedSchemaSize > MAX_REFERENCED_SCHEMA_SIZE) {
                throw new IllegalArgumentException("AsyncAPI document's payload schemas need more than "
                    + MAX_REFERENCED_SCHEMA_SIZE + " units of work to resolve their $refs, the limit"
                    + " (AsyncApiParser.MAX_REFERENCED_SCHEMA_SIZE): each referenced definition counts its values and"
                    + " the characters of its keys and strings again for every payload it is grafted into; let messages"
                    + " share one payload schema, or split the document into smaller documents");
            }
        }
    }

    private static final class Target {
        private final JsonPointer pointer;
        private final String section;
        private final JsonNode node;
        private final List<String> refs;
        private final long size;

        private Target(JsonPointer pointer, String section, JsonNode node, List<String> refs, long size) {
            this.pointer = pointer;
            this.section = section;
            this.node = node;
            this.refs = refs;
            this.size = size;
        }
    }

    private static final class Scan {
        private final List<String> refs;
        private final long size;

        private Scan(List<String> refs, long size) {
            this.refs = refs;
            this.size = size;
        }
    }

    // ---- AsyncAPI 2.x ----

    private List<AsyncApiChannel> parseV2Channels(JsonNode root, ParseState state) {
        List<AsyncApiChannel> result = new ArrayList<>();
        JsonNode channelsNode = root.get("channels");
        if (channelsNode == null || !channelsNode.isObject()) {
            return result;
        }

        Iterator<Map.Entry<String, JsonNode>> fields = channelsNode.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String channelName = entry.getKey();
            JsonNode channelDef = resolveRef(state, entry.getValue());

            // Try publish, then subscribe — capture the operation node for bindings
            JsonNode operationNode = findV2Operation(channelDef);
            JsonNode messageNode = (operationNode != null) ? resolveRef(state, operationNode.get("message")) : null;
            if (messageNode == null) {
                result.add(new AsyncApiChannel(channelName, List.of(), null));
                continue;
            }

            // Parse MQTT operation bindings (qos, retain) — channel-level
            Integer mqttQos = parseMqttQos(operationNode);
            Boolean mqttRetain = parseMqttRetain(operationNode);

            // Parse AMQP channel binding (bindings.amqp lives on the channel in both v2 and v3)
            AmqpBinding amqpBinding = parseAmqpBinding(channelDef);

            // Check for oneOf (multi-message in AsyncAPI 2.x)
            JsonNode oneOf = messageNode.get("oneOf");
            state.add(oneOf != null && oneOf.isArray() && oneOf.size() > 1 ? oneOf.size() : 1);
            if (oneOf != null && oneOf.isArray() && oneOf.size() > 1) {
                List<AsyncApiMessage> allMessages = new ArrayList<>();
                List<JsonNode> firstExamples = null;
                JsonNode firstPayloadSchema = null;
                String firstKafkaKey = null;
                String firstCorrelationIdLoc = null;
                boolean isFirst = true;

                for (JsonNode oneOfEntry : oneOf) {
                    JsonNode variant = resolveRef(state, oneOfEntry);
                    if (variant == null || !variant.isObject()) {
                        continue;
                    }
                    List<JsonNode> variantExamples = new ArrayList<>();
                    JsonNode variantSchema = null;

                    JsonNode payload = resolveRef(state, variant.get("payload"));
                    if (payload != null) {
                        variantSchema = state.selfContained(payload);
                        JsonNode payloadExample = payload.get("example");
                        if (payloadExample != null) {
                            variantExamples.add(payloadExample);
                        }
                    }

                    JsonNode variantMsgExamples = variant.get("examples");
                    if (variantMsgExamples != null && variantMsgExamples.isArray()) {
                        for (JsonNode ex : variantMsgExamples) {
                            JsonNode exPayload = ex.get("payload");
                            if (exPayload != null) {
                                variantExamples.add(exPayload);
                            }
                        }
                    }

                    String variantKafkaKey = parseKafkaKeyFromMessage(variant);
                    String variantCorrelationId = parseCorrelationIdLocation(state, variant);

                    // Use the message name if available (e.g. from messageId or name field)
                    String msgName = textOrNull(variant, "name");
                    allMessages.add(new AsyncApiMessage(msgName, variantSchema, variantExamples,
                        variantKafkaKey, variantCorrelationId));

                    if (isFirst) {
                        firstExamples = variantExamples;
                        firstPayloadSchema = variantSchema;
                        firstKafkaKey = variantKafkaKey;
                        firstCorrelationIdLoc = variantCorrelationId;
                        isFirst = false;
                    }
                }

                if (!allMessages.isEmpty()) {
                    List<AsyncApiMessage> explicitMessages = allMessages.size() > 1 ? allMessages : null;
                    result.add(new AsyncApiChannel(channelName,
                        firstExamples != null ? firstExamples : List.of(),
                        firstPayloadSchema,
                        mqttQos, mqttRetain, firstKafkaKey, explicitMessages, firstCorrelationIdLoc, amqpBinding));
                } else {
                    // All oneOf entries were malformed — fall through to empty channel
                    result.add(new AsyncApiChannel(channelName, List.of(), null,
                        mqttQos, mqttRetain, null, null, null, amqpBinding));
                }
            } else {
                // Single message (no oneOf, or oneOf with 0-1 entries)
                JsonNode singleMsg = messageNode;
                // If oneOf has exactly 1 entry, use that entry
                if (oneOf != null && oneOf.isArray() && oneOf.size() == 1) {
                    JsonNode single = resolveRef(state, oneOf.get(0));
                    if (single != null && single.isObject()) {
                        singleMsg = single;
                    }
                }

                List<JsonNode> examples = new ArrayList<>();
                JsonNode payloadSchema = null;

                JsonNode payload = resolveRef(state, singleMsg.get("payload"));
                if (payload != null) {
                    payloadSchema = state.selfContained(payload);
                    // Check for inline example on payload
                    JsonNode payloadExample = payload.get("example");
                    if (payloadExample != null) {
                        examples.add(payloadExample);
                    }
                }

                // Check for message-level examples array (AsyncAPI 2.x extended)
                JsonNode messageExamples = singleMsg.get("examples");
                if (messageExamples != null && messageExamples.isArray()) {
                    for (JsonNode ex : messageExamples) {
                        JsonNode exPayload = ex.get("payload");
                        if (exPayload != null) {
                            examples.add(exPayload);
                        }
                    }
                }

                // Parse Kafka message key binding
                String kafkaKey = parseKafkaKeyFromMessage(singleMsg);

                // Parse correlation ID location
                String correlationIdLoc = parseCorrelationIdLocation(state, singleMsg);

                result.add(new AsyncApiChannel(channelName, examples, payloadSchema,
                    mqttQos, mqttRetain, kafkaKey, null, correlationIdLoc, amqpBinding));
            }
        }

        return result;
    }

    /**
     * Find the v2 operation node (publish preferred, then subscribe).
     * Returns the operation node itself (not the message), so callers can
     * read operation-level bindings.
     */
    private JsonNode findV2Operation(JsonNode channelDef) {
        JsonNode publish = channelDef.get("publish");
        if (publish != null && publish.get("message") != null) {
            return publish;
        }
        JsonNode subscribe = channelDef.get("subscribe");
        if (subscribe != null && subscribe.get("message") != null) {
            return subscribe;
        }
        return null;
    }

    // ---- AsyncAPI 3.x ----

    private List<AsyncApiChannel> parseV3Channels(JsonNode root, ParseState state) {
        List<AsyncApiChannel> result = new ArrayList<>();
        JsonNode channelsNode = root.get("channels");
        if (channelsNode == null || !channelsNode.isObject()) {
            return result;
        }

        Iterator<Map.Entry<String, JsonNode>> fields = channelsNode.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String channelName = entry.getKey();
            JsonNode channelDef = resolveRef(state, entry.getValue());

            JsonNode messagesNode = channelDef.get("messages");
            if (messagesNode == null || !messagesNode.isObject()) {
                result.add(new AsyncApiChannel(channelName, List.of(), null));
                continue;
            }

            state.add(messagesNode.size());
            Iterator<Map.Entry<String, JsonNode>> msgFields = messagesNode.fields();
            if (!msgFields.hasNext()) {
                result.add(new AsyncApiChannel(channelName, List.of(), null));
                continue;
            }

            // Parse MQTT bindings: in v3, operation bindings live in the
            // top-level 'operations' section (not on channels). As a
            // best-effort, check for channel-level bindings.mqtt.
            // Full v3 operation-binding navigation is deferred.
            Integer mqttQos = parseMqttQos(channelDef);
            Boolean mqttRetain = parseMqttRetain(channelDef);

            // Parse AMQP channel binding (bindings.amqp lives on the channel in v3)
            AmqpBinding amqpBinding = parseAmqpBinding(channelDef);

            // Iterate ALL message definitions in this channel
            List<AsyncApiMessage> allMessages = new ArrayList<>();
            List<JsonNode> firstExamples = null;
            JsonNode firstPayloadSchema = null;
            String firstKafkaKey = null;
            String firstCorrelationIdLoc = null;
            boolean isFirst = true;

            while (msgFields.hasNext()) {
                Map.Entry<String, JsonNode> msgEntry = msgFields.next();
                String msgName = msgEntry.getKey();
                JsonNode msgDef = msgEntry.getValue();

                // Resolve $ref if present
                msgDef = resolveRef(state, msgDef);

                List<JsonNode> examples = new ArrayList<>();
                JsonNode payloadSchema = null;

                JsonNode payload = resolveRef(state, msgDef.get("payload"));
                if (payload != null) {
                    payloadSchema = state.selfContained(payload);
                }

                // Check for examples array
                JsonNode msgExamples = msgDef.get("examples");
                if (msgExamples != null && msgExamples.isArray()) {
                    for (JsonNode ex : msgExamples) {
                        JsonNode exPayload = ex.get("payload");
                        if (exPayload != null) {
                            examples.add(exPayload);
                        }
                    }
                }

                // Parse Kafka message key binding from the message definition
                String kafkaKey = parseKafkaKeyFromMessage(msgDef);

                // Parse correlation ID location
                String correlationIdLoc = parseCorrelationIdLocation(state, msgDef);

                allMessages.add(new AsyncApiMessage(msgName, payloadSchema, examples,
                    kafkaKey, correlationIdLoc));

                // Preserve first message's fields for backward compatibility
                if (isFirst) {
                    firstExamples = examples;
                    firstPayloadSchema = payloadSchema;
                    firstKafkaKey = kafkaKey;
                    firstCorrelationIdLoc = correlationIdLoc;
                    isFirst = false;
                }
            }

            // Build the channel: use explicit messages list only when >1 message
            List<AsyncApiMessage> explicitMessages = allMessages.size() > 1 ? allMessages : null;

            result.add(new AsyncApiChannel(channelName, firstExamples, firstPayloadSchema,
                mqttQos, mqttRetain, firstKafkaKey, explicitMessages, firstCorrelationIdLoc, amqpBinding));
        }

        return result;
    }

    // ---- Binding extraction helpers ----

    /**
     * Extract the AMQP channel binding from {@code channelDef.bindings.amqp}.
     * <p>
     * Reads the {@code is} discriminator ({@code routingKey} / {@code queue}),
     * the {@code exchange} object ({@code name}/{@code type}/{@code durable}),
     * the {@code queue} object ({@code name}/{@code durable}), and an optional
     * top-level {@code routingKey} extension. Returns null when no
     * {@code bindings.amqp} object is present (never throws).
     */
    private AmqpBinding parseAmqpBinding(JsonNode channelDef) {
        try {
            if (channelDef == null) {
                return null;
            }
            JsonNode bindings = channelDef.get("bindings");
            if (bindings == null) {
                return null;
            }
            JsonNode amqp = bindings.get("amqp");
            if (amqp == null || !amqp.isObject()) {
                return null;
            }

            // Discriminator: 'is' = routingKey (default) | queue
            AmqpBinding.ChannelType channelType = AmqpBinding.ChannelType.ROUTING_KEY;
            JsonNode isNode = amqp.get("is");
            if (isNode != null && isNode.isTextual() && "queue".equalsIgnoreCase(isNode.asText())) {
                channelType = AmqpBinding.ChannelType.QUEUE;
            }

            // Exchange object
            String exchangeName = null;
            String exchangeType = null;
            boolean exchangeDurable = true;
            JsonNode exchange = amqp.get("exchange");
            if (exchange != null && exchange.isObject()) {
                exchangeName = textOrNull(exchange, "name");
                exchangeType = textOrNull(exchange, "type");
                JsonNode durable = exchange.get("durable");
                if (durable != null && durable.isBoolean()) {
                    exchangeDurable = durable.asBoolean();
                }
            }

            // Queue object
            String queueName = null;
            boolean queueDurable = true;
            JsonNode queue = amqp.get("queue");
            if (queue != null && queue.isObject()) {
                queueName = textOrNull(queue, "name");
                JsonNode durable = queue.get("durable");
                if (durable != null && durable.isBoolean()) {
                    queueDurable = durable.asBoolean();
                }
            }

            // Optional explicit routing key (extension; AsyncAPI itself uses the channel name)
            String routingKey = textOrNull(amqp, "routingKey");

            return new AmqpBinding(channelType, exchangeName, exchangeType, exchangeDurable,
                queueName, queueDurable, routingKey);
        } catch (Exception e) {
            LOG.warn("Failed to parse AMQP channel binding: {}", ReportedText.cut(e.getMessage(), MAX_LOGGED_TEXT_LENGTH));
            return null;
        }
    }

    /**
     * Extract MQTT QoS from {@code node.bindings.mqtt.qos} (int 0/1/2).
     * Returns null when absent, non-integer, or out of range (never throws).
     */
    private Integer parseMqttQos(JsonNode node) {
        try {
            JsonNode bindings = node.get("bindings");
            if (bindings == null) {
                return null;
            }
            JsonNode mqtt = bindings.get("mqtt");
            if (mqtt == null) {
                return null;
            }
            JsonNode qosNode = mqtt.get("qos");
            if (qosNode != null && qosNode.isNumber()) {
                int qos = qosNode.asInt();
                if (qos >= 0 && qos <= 2) {
                    return qos;
                }
                LOG.warn("Ignoring MQTT QoS binding with out-of-range value: {}", qos);
            }
        } catch (Exception e) {
            LOG.warn("Failed to parse MQTT QoS binding: {}", ReportedText.cut(e.getMessage(), MAX_LOGGED_TEXT_LENGTH));
        }
        return null;
    }

    /**
     * Extract MQTT retain flag from {@code node.bindings.mqtt.retain} (boolean).
     * Returns null when absent or non-boolean (never throws).
     */
    private Boolean parseMqttRetain(JsonNode node) {
        try {
            JsonNode bindings = node.get("bindings");
            if (bindings == null) {
                return null;
            }
            JsonNode mqtt = bindings.get("mqtt");
            if (mqtt == null) {
                return null;
            }
            JsonNode retainNode = mqtt.get("retain");
            if (retainNode != null && retainNode.isBoolean()) {
                return retainNode.asBoolean();
            }
        } catch (Exception e) {
            LOG.warn("Failed to parse MQTT retain binding: {}", ReportedText.cut(e.getMessage(), MAX_LOGGED_TEXT_LENGTH));
        }
        return null;
    }

    /**
     * Extract a literal Kafka message key from {@code messageNode.bindings.kafka.key}.
     * <p>
     * The binding's {@code key} may be:
     * <ul>
     *   <li>a scalar literal (string/number) — used directly</li>
     *   <li>a schema with {@code const} — the const value</li>
     *   <li>a schema with {@code example} — the example value</li>
     *   <li>a schema with {@code examples[0]} — the first example</li>
     *   <li>a bare schema with no literal — returns null (not derivable)</li>
     * </ul>
     * Returns null when absent or not derivable (never throws).
     */
    private String parseKafkaKeyFromMessage(JsonNode messageNode) {
        try {
            JsonNode bindings = messageNode.get("bindings");
            if (bindings == null) {
                return null;
            }
            JsonNode kafka = bindings.get("kafka");
            if (kafka == null) {
                return null;
            }
            JsonNode keyNode = kafka.get("key");
            if (keyNode == null) {
                return null;
            }

            // Direct scalar value
            if (keyNode.isTextual()) {
                return keyNode.asText();
            }
            if (keyNode.isNumber()) {
                return keyNode.asText();
            }

            // Schema-like object: try const, example, examples[0]
            if (keyNode.isObject()) {
                JsonNode constNode = keyNode.get("const");
                if (constNode != null && constNode.isValueNode()) {
                    return constNode.asText();
                }
                JsonNode exampleNode = keyNode.get("example");
                if (exampleNode != null && exampleNode.isValueNode()) {
                    return exampleNode.asText();
                }
                JsonNode examplesNode = keyNode.get("examples");
                if (examplesNode != null && examplesNode.isArray() && examplesNode.size() > 0) {
                    JsonNode first = examplesNode.get(0);
                    if (first != null && first.isValueNode()) {
                        return first.asText();
                    }
                }
                // Bare schema with no derivable literal — return null
            }
        } catch (Exception e) {
            LOG.warn("Failed to parse Kafka key binding: {}", ReportedText.cut(e.getMessage(), MAX_LOGGED_TEXT_LENGTH));
        }
        return null;
    }

    /**
     * Extract the correlation ID location runtime expression from a message node.
     * <p>
     * The {@code correlationId} field may be:
     * <ul>
     *   <li>An inline object with {@code location} (and optional {@code description})</li>
     *   <li>A {@code $ref} to {@code #/components/correlationIds/<name>}</li>
     * </ul>
     * Returns null when absent, malformed, or not resolvable.
     *
     * @throws IllegalArgumentException if the location, or the {@code $ref} to it, passes a limit
     */
    private String parseCorrelationIdLocation(ParseState state, JsonNode messageNode) {
        String location = parseCorrelationIdLocationUnchecked(state, messageNode);
        if (location != null) {
            // the location is walked into every published payload, so it is bounded like a $ref
            if (location.length() > MAX_CORRELATION_ID_LOCATION_LENGTH) {
                throw new IllegalArgumentException("correlationId location " + location.substring(0, 100)
                    + "... is longer than " + MAX_CORRELATION_ID_LOCATION_LENGTH
                    + " characters, the limit (AsyncApiParser.MAX_CORRELATION_ID_LOCATION_LENGTH)");
            }
            checkPointerSegments("correlationId location", location);
        }
        return location;
    }

    private String parseCorrelationIdLocationUnchecked(ParseState state, JsonNode messageNode) {
        try {
            JsonNode correlationIdNode = messageNode.get("correlationId");
            if (correlationIdNode == null) {
                return null;
            }

            // Resolve $ref if present (e.g. $ref: #/components/correlationIds/myId)
            correlationIdNode = resolveRef(state, correlationIdNode);

            if (correlationIdNode != null && correlationIdNode.isObject()) {
                JsonNode locationNode = correlationIdNode.get("location");
                if (locationNode != null && locationNode.isTextual()) {
                    return locationNode.asText();
                }
            }
        } catch (IllegalArgumentException e) {
            // a limit refused while resolving the correlationId's $ref
            throw e;
        } catch (Exception e) {
            LOG.warn("Failed to parse correlationId from message: {}", ReportedText.cut(e.getMessage(), MAX_LOGGED_TEXT_LENGTH));
        }
        return null;
    }

    /**
     * Resolves a local {@code $ref} ({@code #/...} JSON Pointer, with {@code ~0} and {@code ~1} escapes) against the
     * document, following a reference that resolves to another reference for up to {@link #MAX_REF_HOPS} hops.
     * Returns {@code node} itself when it holds no local reference, or when the reference cannot be resolved, loops
     * or chains too far, each logged at WARN.
     */
    private JsonNode resolveRef(ParseState state, JsonNode node) {
        JsonNode current = node;
        Set<String> followed = new HashSet<>();
        while (current != null) {
            String refPath = localRef(current);
            if (refPath == null) {
                return current;
            }
            if (!followed.add(refPath)) {
                state.warnUnresolved(refPath, "refers back to itself");
                return node;
            }
            if (followed.size() > MAX_REF_HOPS) {
                state.warnUnresolved(refPath, "is more than " + MAX_REF_HOPS + " references deep (AsyncApiParser.MAX_REF_HOPS)");
                return node;
            }
            JsonNode resolved = at(state.root, refPath);
            if (resolved == null) {
                state.warnUnresolved(refPath, "points at nothing");
                return node;
            }
            current = resolved;
        }
        return null;
    }

    private static void checkPointerSegments(String refPath) {
        checkPointerSegments("$ref", refPath);
    }

    private static void checkPointerSegments(String what, String refPath) {
        int segments = 0;
        for (int i = 0; i < refPath.length(); i++) {
            if (refPath.charAt(i) == '/' && ++segments > MAX_REF_POINTER_SEGMENTS) {
                throw new IllegalArgumentException(what + " " + refPath.substring(0, Math.min(refPath.length(), 100))
                    + "... has more than " + MAX_REF_POINTER_SEGMENTS
                    + " path segments, the limit (AsyncApiParser.MAX_REF_POINTER_SEGMENTS)");
            }
        }
    }

    private static String localRef(JsonNode node) {
        JsonNode ref = node.get("$ref");
        return ref != null && ref.isTextual() && ref.asText().startsWith("#/") ? ref.asText() : null;
    }

    private static JsonNode at(JsonNode root, String refPath) {
        checkPointerSegments(refPath);
        try {
            JsonNode resolved = root.at(JsonPointer.compile(refPath.substring(1)));
            return resolved.isMissingNode() ? null : resolved;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String textOrNull(JsonNode node, String fieldName) {
        JsonNode child = node.get(fieldName);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }
}
