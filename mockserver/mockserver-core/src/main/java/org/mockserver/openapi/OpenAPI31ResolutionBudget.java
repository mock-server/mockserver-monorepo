package org.mockserver.openapi;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.SerializableString;
import com.fasterxml.jackson.core.util.JsonGeneratorDelegate;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.v3.core.util.Json31;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.parser.reference.DereferencerContext;
import io.swagger.v3.parser.reference.DereferencersFactory;
import io.swagger.v3.parser.reference.IdsTraverser;
import io.swagger.v3.parser.reference.OpenAPIDereferencer;
import io.swagger.v3.parser.reference.OpenAPI31Traverser;
import io.swagger.v3.parser.reference.OpenAPIDereferencer31;
import io.swagger.v3.parser.reference.Reference;
import io.swagger.v3.parser.reference.ReferenceVisitor;
import io.swagger.v3.parser.reference.Traverser;

import java.io.IOException;
import java.io.Writer;
import java.util.AbstractSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

import static org.apache.commons.lang3.StringUtils.isBlank;

/**
 * Bounds what swagger-parser keeps, and the work it does, to resolve the {@code $ref}s of an OpenAPI 3.1 spec. The
 * characters of every fragment it reads, every copy it builds and the text it keeps of every copy it takes are
 * counted against a limit that is a multiple of the size of the spec and of the documents it loads, or a fixed minimum
 * if that is more; those, the text of every copy it writes, every further use of an object it has resolved and every
 * comparison it makes to find a schema it is already inside of are counted against {@link #WORK_FACTOR} times that
 * multiple. Past either limit, resolving stops
 * doing work and the spec is refused once the parse returns.
 *
 * <p>The CPU time the whole load has used on its thread is checked, by {@link OpenAPILoadCpuLimit}, wherever work is
 * counted, before each {@code $id} search and at each object that search visits; past its limit too, resolving stops
 * and the spec is refused.</p>
 *
 * <p>The documents a spec references are read through the same loader swagger-parser uses and are parsed with
 * MockServer's YAML limits, then handed to swagger-parser as JSON, so their size is known and counted.</p>
 *
 * <p>The resolver is installed once, ahead of swagger-parser's own; it only counts on a thread parsing through
 * {@link #whileParsing}, and resolves exactly as swagger-parser's own does everywhere else.</p>
 */
final class OpenAPI31ResolutionBudget {

    /**
     * How many times further than the objects it builds the work of resolving a spec may go: every use of a resolved
     * object is walked, and hashed, again by each later step, and every copy is written out, though neither builds
     * more objects.
     */
    static final long WORK_FACTOR = 16L;
    /**
     * The work counted for each schema object in each use of a resolved schema, beyond its characters: every later
     * step walks, hashes and compares each use field by field, which costs far more than its characters when it is
     * small. Copies and comparisons are counted by their characters alone.
     */
    static final long SCHEMA_WORK_CHARACTERS = 12L;
    private static final char SEGMENT_MARKER = '\u0001';
    // a schema written in fewer characters is kept in the text that holds it
    private static final int SHARED_SEGMENT_LENGTH = 64;
    private static final ThreadLocal<OpenAPI31ResolutionBudget> CURRENT = new ThreadLocal<>();
    private static final ObjectNode EMPTY_OBJECT = JsonNodeFactory.instance.objectNode();
    private static boolean installed;
    // told, on the parsing thread, how many schema comparisons each parse made, so a test can count work rather than time
    static volatile LongConsumer comparisonObserver;

    private final OpenAPIExpansionLimits limits;
    private final OpenAPILoadCpuLimit cpu;
    private OpenAPISpecTooLargeException cpuRefusal;
    private final Map<JsonNode, Long> fragmentCharacters = new IdentityHashMap<>();
    private final Map<Object, Long> sharedCharacters = new IdentityHashMap<>();
    private final Map<Object, Long> comparedCharacters = new IdentityHashMap<>();
    private final Map<String, Integer> segmentIds = new HashMap<>();
    private final List<String> segments = new ArrayList<>();
    private final List<Long> segmentLengths = new ArrayList<>();
    private long specCharacters;
    private long charged;
    private long comparisons;
    private long kept;
    private boolean exceeded;
    private boolean keptTooMuch;
    private OpenAPISpecTooLargeException refused;
    private CheckedOpenAPIV3Parser documents;

    private OpenAPI31ResolutionBudget(OpenAPIExpansionLimits limits, long loadCpuSeconds) {
        this.limits = limits;
        this.cpu = OpenAPILoadCpuLimit.start(loadCpuSeconds);
    }

    /**
     * @return the refusal of the load on this thread once it has used more CPU time than it may, else null
     */
    static OpenAPISpecTooLargeException cpuTimeRefusal() {
        OpenAPI31ResolutionBudget budget = CURRENT.get();
        return budget != null && budget.outOfCpuTime(budget.cpu.passed()) ? budget.cpuRefusal : null;
    }

    /**
     * Refuses the spec once {@code passed}, which stops resolution as past either limit.
     *
     * @return whether the load has used more CPU time than it may
     */
    private boolean outOfCpuTime(boolean passed) {
        if (passed && cpuRefusal == null) {
            cpuRefusal = cpu.refusal();
            refuse(cpuRefusal);
        }
        return cpuRefusal != null;
    }

    private boolean outOfCpuTime() {
        return outOfCpuTime(!exceeded && cpu.passed());
    }

    /**
     * Has the documents resolution reads counted by {@code parser}, which counts them as read.
     */
    static void countDocumentsWith(CheckedOpenAPIV3Parser parser) {
        OpenAPI31ResolutionBudget budget = CURRENT.get();
        if (budget != null) {
            budget.documents = parser;
        }
    }

    static synchronized void install() {
        if (!installed) {
            DereferencersFactory.getInstance().addDereferencer(new BudgetedDereferencer());
            installed = true;
        }
    }

    /**
     * Runs {@code parse} with the 3.1 resolution it triggers on this thread counted, and the CPU time it uses on this
     * thread limited to {@code loadCpuSeconds} (0 for no limit).
     *
     * @throws IllegalArgumentException when resolving went past the limit
     */
    static <T> T whileParsing(OpenAPIExpansionLimits limits, long loadCpuSeconds, Supplier<T> parse) {
        install();
        OpenAPI31ResolutionBudget outer = CURRENT.get();
        OpenAPI31ResolutionBudget budget = new OpenAPI31ResolutionBudget(limits, loadCpuSeconds);
        CURRENT.set(budget);
        T parsed;
        try {
            parsed = parse.get();
        } catch (RuntimeException | Error failure) {
            budget.throwIfRefused();
            throw failure;
        } finally {
            if (outer != null) {
                CURRENT.set(outer);
            } else {
                CURRENT.remove();
            }
            LongConsumer observer = comparisonObserver;
            if (observer != null) {
                observer.accept(budget.comparisons);
            }
        }
        budget.throwIfRefused();
        return parsed;
    }

    private void throwIfRefused() {
        if (refused != null) {
            throw refused;
        }
        if (exceeded) {
            throw tooLarge();
        }
    }

    /**
     * Refuses the spec, so resolution stops, as past either limit, and reads no further document.
     */
    private void refuse(OpenAPISpecTooLargeException refusal) {
        if (refused == null) {
            refused = refusal;
        }
        exceeded = true;
    }

    private OpenAPISpecTooLargeException tooLarge() {
        if (keptTooMuch) {
            return new OpenAPISpecTooLargeException("resolving its $ref references would build more than " + keptLimit() + " characters, " + limits.describe("maxOpenAPIReferenceGrowth", limits.referenceGrowth(), specCharacters));
        }
        return new OpenAPISpecTooLargeException("resolving its $ref references would build more than " + limit() + " characters, the larger of " + WORK_FACTOR + " times maxOpenAPIReferenceGrowth (" + limits.referenceGrowth() + ") times its own size of " + specCharacters + " characters and minOpenAPIGrowthCharacters (" + limits.minimumCharacters() + "), counting each use of a resolved schema, and " + SCHEMA_WORK_CHARACTERS + " more for each schema object in it; raise maxOpenAPIReferenceGrowth or minOpenAPIGrowthCharacters to load it");
    }

    private long limit() {
        return limits.limit(specCharacters, OpenAPISchemaExpansion.multiply(limits.referenceGrowth(), WORK_FACTOR));
    }

    private long keptLimit() {
        return limits.limit(specCharacters, limits.referenceGrowth());
    }

    private void allow(long characters) {
        specCharacters = OpenAPISchemaExpansion.add(specCharacters, characters);
    }

    /**
     * @return whether the characters fit, which they no longer do once the limit has been passed
     */
    private boolean charge(long characters) {
        if (!exceeded && !outOfCpuTime()) {
            long total = OpenAPISchemaExpansion.add(charged, characters);
            if (total > limit()) {
                exceeded = true;
            } else {
                charged = total;
            }
        }
        return !exceeded;
    }

    /**
     * Charges characters that resolution keeps, against both limits.
     *
     * @return whether they fit
     */
    private boolean chargeKept(long characters) {
        if (!exceeded) {
            long total = OpenAPISchemaExpansion.add(kept, characters);
            if (total > keptLimit()) {
                exceeded = true;
                keptTooMuch = true;
            } else {
                kept = total;
            }
        }
        return charge(characters);
    }

    /**
     * Takes a copy as swagger-parser does, by writing the object as JSON, but keeps only that text until the copy is
     * first used, as most never are. The text of each object in it, such as a schema or an example, is kept once
     * however many copies hold it, so copies that hold the same resolved object share its text.
     */
    private Object takeCopy(Object entity, Class<?> type) {
        int segmentCount = segments.size();
        long retained = 0;
        String root;
        CopyWriter writer = new CopyWriter(this, limit() - charged);
        try {
            Json31.mapper().writer().writeValue(writer.generator(writer.root), entity);
            root = writer.root.toString();
            charge(writer.written);
        } catch (IOException | RuntimeException failure) {
            // Jackson wraps what a nested serializer's output throws, so the writer records passing the cap
            if (writer.tooLarge) {
                exceeded = true;
                return entity;
            }
            throw failure instanceof RuntimeException runtimeException ? runtimeException : new IllegalStateException(failure);
        }
        for (int id = segmentCount; id < segments.size(); id++) {
            retained = OpenAPISchemaExpansion.add(retained, segments.get(id).length());
        }
        chargeKept(OpenAPISchemaExpansion.add(retained, root.length()));
        return new TakenCopy(root, expandedLength(root), type);
    }

    /**
     * @return the copy, built as swagger-parser builds it, or an empty object once past a limit
     */
    @SuppressWarnings("unchecked")
    private Object build(TakenCopy copy) {
        if (exceeded || !chargeKept(copy.length)) {
            return emptyCopy(null, (Class<Object>) copy.type);
        }
        StringBuilder json = new StringBuilder((int) Math.min(copy.length, Integer.MAX_VALUE - 8));
        expand(copy.text, json);
        try {
            return Json31.mapper().readValue(json.toString(), copy.type);
        } catch (JsonProcessingException jsonProcessingException) {
            throw new RuntimeException(jsonProcessingException);
        }
    }

    private int segment(String text) {
        Integer id = segmentIds.get(text);
        if (id == null) {
            id = segments.size();
            segments.add(text);
            segmentLengths.add(expandedLength(text));
            segmentIds.put(text, id);
        }
        return id;
    }

    private long expandedLength(String text) {
        long length = 0;
        int index = 0;
        while (index < text.length()) {
            int marker = text.indexOf(SEGMENT_MARKER, index);
            if (marker < 0) {
                length += text.length() - index;
                break;
            }
            int end = text.indexOf(SEGMENT_MARKER, marker + 1);
            length = OpenAPISchemaExpansion.add(length + marker - index, segmentLengths.get(Integer.parseInt(text, marker + 1, end, 10)));
            index = end + 1;
        }
        return length;
    }

    private void expand(String text, StringBuilder json) {
        int index = 0;
        while (index < text.length()) {
            int marker = text.indexOf(SEGMENT_MARKER, index);
            if (marker < 0) {
                json.append(text, index, text.length());
                return;
            }
            int end = text.indexOf(SEGMENT_MARKER, marker + 1);
            json.append(text, index, marker);
            expand(segments.get(Integer.parseInt(text, marker + 1, end, 10)), json);
            index = end + 1;
        }
    }

    private long fragmentCharacters(JsonNode node) {
        Long characters = fragmentCharacters.get(node);
        if (characters == null) {
            characters = writtenCharacters(node);
            fragmentCharacters.put(node, characters);
        }
        return characters;
    }

    /**
     * Charges another use of an object swagger-parser has already resolved, as if it were copied again, because the
     * resolved document holds it once per use and every later step walks, and hashes, each of them.
     *
     * @return the object, or an empty one once the limit has been passed
     */
    @SuppressWarnings("unchecked")
    private Object chargeUse(Object shared) {
        if (!exceeded) {
            Long characters = sharedCharacters.get(shared);
            if (characters == null) {
                characters = workCharacters(shared, limit() - charged);
                sharedCharacters.put(shared, characters);
            }
            charge(characters);
        }
        return exceeded ? emptyCopy(shared, (Class<Object>) shared.getClass()) : shared;
    }

    /**
     * @return the work counted for comparing {@code value} with another object: the characters it writes, as first
     * measured, and at least one
     */
    private long comparedCharacters(Object value) {
        if (exceeded || value == null) {
            return 1;
        }
        Long characters = comparedCharacters.get(value);
        if (characters == null) {
            characters = Math.max(1, writtenCharacters(value, limit() - charged));
            charge(characters);
            comparedCharacters.put(value, characters);
        }
        return characters;
    }

    private static long writtenCharacters(Object value) {
        return writtenCharacters(value, Long.MAX_VALUE);
    }

    /**
     * @return the characters {@code value} writes, or a count past {@code cap} as soon as it writes more than that
     */
    private static long writtenCharacters(Object value, long cap) {
        CountingWriter counter = new CountingWriter(cap);
        try {
            Json31.mapper().writeValue(counter, value);
        } catch (IOException | RuntimeException failure) {
            if (counter.count > cap) {
                return counter.count;
            }
            throw failure instanceof RuntimeException runtimeException ? runtimeException : new IllegalStateException(failure);
        }
        return counter.count;
    }

    /**
     * @return the characters {@code value} writes with each schema object in it counted
     * {@link #SCHEMA_WORK_CHARACTERS} more, or a count past {@code cap} as soon as it passes that
     */
    private static long workCharacters(Object value, long cap) {
        CountingWriter counter = new CountingWriter(cap);
        try {
            JsonGenerator generator = new SchemaWeightingGenerator(Json31.mapper().writer().createGenerator(counter), counter);
            Json31.mapper().writer().writeValue(generator, value);
            generator.flush();
        } catch (IOException | RuntimeException failure) {
            if (counter.count > cap) {
                return counter.count;
            }
            throw failure instanceof RuntimeException runtimeException ? runtimeException : new IllegalStateException(failure);
        }
        return counter.count;
    }

    /**
     * @return what {@code value} weighs as the YAML check weighs a copy, from the characters it writes, its names and
     * its objects and arrays, or a count past {@code cap} as soon as it passes that
     */
    static long weightedCharacters(Object value, long cap) {
        CountingWriter counter = new CountingWriter(cap, OpenAPIYamlCheck.COPIED_CHARACTER_WEIGHT);
        try {
            JsonGenerator generator = new CopyWeightingGenerator(Json31.mapper().writer().createGenerator(counter), counter);
            Json31.mapper().writer().writeValue(generator, value);
            generator.flush();
        } catch (IOException | RuntimeException failure) {
            if (counter.count > cap) {
                return counter.count;
            }
            throw failure instanceof RuntimeException runtimeException ? runtimeException : new IllegalStateException(failure);
        }
        return counter.count;
    }

    private static final class BudgetedDereferencer extends OpenAPIDereferencer31 {

        @Override
        public void dereference(DereferencerContext context, Iterator<OpenAPIDereferencer> chain) {
            OpenAPI31ResolutionBudget budget = CURRENT.get();
            if (budget != null && context.getOpenApi() != null) {
                long written = writtenCharacters(context.getOpenApi());
                // a YAML alias writes out in full wherever it is used, so the document as read is the most it allows
                budget.allow(budget.documents != null ? Math.min(written, budget.documents.documentCharacters()) : written);
                context.setIdsCache(new LoadingIdsCache(context, budget));
            }
            super.dereference(context, chain);
        }

        @Override
        public Traverser buildTraverser(DereferencerContext context) {
            OpenAPI31ResolutionBudget budget = CURRENT.get();
            return budget != null ? new BudgetedTraverser(context, budget) : super.buildTraverser(context);
        }
    }

    private static final class BudgetedTraverser extends OpenAPI31Traverser {
        private final OpenAPI31ResolutionBudget budget;

        private BudgetedTraverser(DereferencerContext context, OpenAPI31ResolutionBudget budget) {
            super(context);
            this.budget = budget;
            this.visitedMap = new ChargedUses(budget);
            this.visiting = new ChargedVisits(budget);
        }

        @Override
        @SuppressWarnings({"rawtypes", "unchecked"})
        public Schema traverseSchema(Schema schema, ReferenceVisitor visitor, List<String> inheritedIds) {
            if ((budget.exceeded || budget.outOfCpuTime()) && schema != null) {
                return emptyCopy(schema, (Class<Schema>) schema.getClass());
            }
            return super.traverseSchema(schema, visitor, inheritedIds);
        }

        @Override
        public <T> T deserializeFragment(JsonNode node, Class<T> expectedType, String uri, String fragment, Set<String> validationMessages) {
            boolean fits = node != null && budget.chargeKept(budget.fragmentCharacters(node));
            return super.deserializeFragment(fits ? node : EMPTY_OBJECT, expectedType, uri, fragment, validationMessages);
        }

        /**
         * swagger-parser only stores what this returns in {@link #visitedMap}, for a later use of an equal object, so
         * the copy is built when one is first looked up there.
         */
        @Override
        @SuppressWarnings("unchecked")
        public <T> T deepcopy(T entity, Class<T> clazz) {
            if (budget.exceeded) {
                return emptyCopy(entity, clazz);
            }
            Object copy = budget.takeCopy(entity, clazz);
            return budget.exceeded ? emptyCopy(entity, clazz) : (T) copy;
        }
    }

    private static final class TakenCopy {
        private final String text;
        private final long length;
        private final Class<?> type;

        private TakenCopy(String text, long length, Class<?> type) {
            this.text = text;
            this.length = length;
            this.type = type;
        }
    }

    /**
     * Writes a copy with the text of each object in it kept as a segment, and a marker in its place, so the text of an
     * object that several copies hold is kept once; a short one stays inline. Jackson escapes control characters in what
     * it writes, so the marker never occurs in it.
     */
    private static final class CopyWriter {
        private final OpenAPI31ResolutionBudget budget;
        private final long cap;
        private final CappedText root = new CappedText(this);
        private long written;
        private boolean tooLarge;

        private CopyWriter(OpenAPI31ResolutionBudget budget, long cap) {
            this.budget = budget;
            this.cap = cap;
        }

        private JsonGenerator generator(CappedText text) throws IOException {
            return new SegmentingGenerator(this, Json31.mapper().writer().createGenerator(text), text);
        }
    }

    private static final class CappedText extends Writer {
        private final CopyWriter copy;
        private final StringBuilder text = new StringBuilder();

        private CappedText(CopyWriter copy) {
            this.copy = copy;
        }

        private void add(int length) {
            copy.written += length;
            if (copy.written > copy.cap) {
                copy.tooLarge = true;
                throw new ResolutionTooLarge();
            }
        }

        @Override
        public void write(char[] buffer, int offset, int length) {
            add(length);
            text.append(buffer, offset, length);
        }

        @Override
        public void write(String string, int offset, int length) {
            add(length);
            text.append(string, offset, offset + length);
        }

        @Override
        public void write(int character) {
            add(1);
            text.append((char) character);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }

        @Override
        public String toString() {
            return text.toString();
        }
    }

    /**
     * Notes where in the text each object starts, and when the object ends replaces the text it wrote with a marker
     * for its segment, so every object is written once, by one generator.
     */
    private static final class SegmentingGenerator extends JsonGeneratorDelegate {
        private final CopyWriter copy;
        private final CappedText text;
        private final Deque<Segment> open = new ArrayDeque<>();

        private SegmentingGenerator(CopyWriter copy, JsonGenerator generator, CappedText text) {
            super(generator, false);
            this.copy = copy;
            this.text = text;
        }

        private static final class Segment {
            private final int start;
            private int depth = 1;

            private Segment(int start) {
                this.start = start;
            }
        }

        private void started() {
            if (!open.isEmpty()) {
                open.peek().depth++;
            }
        }

        /**
         * @return how many characters have been written, counting those the generator holds that are not yet flushed
         */
        private int position() throws IOException {
            int buffered = delegate.getOutputBuffered();
            if (buffered < 0) {
                delegate.flush();
                buffered = 0;
            }
            return text.text.length() + buffered;
        }

        private void ended() throws IOException {
            Segment segment = open.peek();
            if (segment != null && --segment.depth == 0) {
                open.pop();
                if (position() - segment.start >= SHARED_SEGMENT_LENGTH) {
                    delegate.flush();
                    String written = text.text.substring(segment.start);
                    text.text.setLength(segment.start);
                    text.write(SEGMENT_MARKER + Integer.toString(copy.budget.segment(written)) + SEGMENT_MARKER);
                }
            }
        }

        @Override
        public void writeStartObject(Object forValue) throws IOException {
            if (forValue != null) {
                delegate.writeStartObject(forValue);
                // the object's opening bracket, after any separator, is the last character written
                open.push(new Segment(position() - 1));
            } else {
                started();
                delegate.writeStartObject(forValue);
            }
        }

        @Override
        public void writeStartObject(Object forValue, int size) throws IOException {
            writeStartObject(forValue);
        }

        @Override
        public void writeStartObject() throws IOException {
            started();
            delegate.writeStartObject();
        }

        @Override
        public void writeStartArray() throws IOException {
            started();
            delegate.writeStartArray();
        }

        @Override
        public void writeStartArray(int size) throws IOException {
            started();
            delegate.writeStartArray(size);
        }

        @Override
        public void writeStartArray(Object forValue) throws IOException {
            started();
            delegate.writeStartArray(forValue);
        }

        @Override
        public void writeStartArray(Object forValue, int size) throws IOException {
            started();
            delegate.writeStartArray(forValue, size);
        }

        @Override
        public void writeEndObject() throws IOException {
            delegate.writeEndObject();
            ended();
        }

        @Override
        public void writeEndArray() throws IOException {
            delegate.writeEndArray();
            ended();
        }
    }

    /**
     * Once past the limit the spec is refused, so what a copy holds no longer matters; an empty one keeps the rest of
     * resolution from sharing, and repeatedly hashing, ever larger graphs.
     */
    private static <T> T emptyCopy(T entity, Class<T> clazz) {
        try {
            return clazz.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | RuntimeException noEmptyInstance) {
            return entity;
        }
    }

    /**
     * swagger-parser keeps each object it has resolved here and hands the same one to every later use of an equal
     * object, so these lookups are where a resolved document grows past what was copied.
     */
    private static final class ChargedUses extends HashMap<Object, Object> {
        private final transient OpenAPI31ResolutionBudget budget;

        private ChargedUses(OpenAPI31ResolutionBudget budget) {
            this.budget = budget;
        }

        @Override
        public Object get(Object key) {
            budget.outOfCpuTime();
            Object shared = super.get(key);
            if (shared instanceof TakenCopy copy) {
                shared = budget.build(copy);
                super.put(key, shared);
            }
            return shared != null ? budget.chargeUse(shared) : null;
        }
    }

    /**
     * The set of schemas swagger-parser is inside of, kept as a {@link HashSet} keeps it: by each schema's hash when it
     * was added. A schema resolved in place while inside it can no longer be removed, so equal-looking schemas pile up
     * under one hash and every later one is compared with all of them; each comparison is counted as work, as the
     * characters the schema compared writes.
     */
    private static final class ChargedVisits extends AbstractSet<Object> {
        private final transient OpenAPI31ResolutionBudget budget;
        private final Map<Integer, List<Object>> byAddedHash = new HashMap<>();
        private int size;

        private ChargedVisits(OpenAPI31ResolutionBudget budget) {
            this.budget = budget;
        }

        private int indexOf(List<Object> entries, Object value) {
            if (entries != null && !entries.isEmpty()) {
                long comparison = budget.comparedCharacters(value);
                for (int index = 0; index < entries.size(); index++) {
                    budget.comparisons++;
                    budget.charge(comparison);
                    Object entry = entries.get(index);
                    if (entry == value || (value != null && value.equals(entry))) {
                        return index;
                    }
                }
            }
            return -1;
        }

        /**
         * Once past the limit every schema counts as one swagger-parser is already inside of, so it goes no deeper.
         */
        @Override
        public boolean contains(Object value) {
            return budget.exceeded || budget.outOfCpuTime() || indexOf(byAddedHash.get(Objects.hashCode(value)), value) >= 0;
        }

        @Override
        public boolean add(Object value) {
            if (budget.exceeded || budget.outOfCpuTime()) {
                return false;
            }
            List<Object> entries = byAddedHash.computeIfAbsent(Objects.hashCode(value), hash -> new ArrayList<>(1));
            if (indexOf(entries, value) >= 0) {
                return false;
            }
            entries.add(value);
            size++;
            return true;
        }

        @Override
        public boolean remove(Object value) {
            int hash = Objects.hashCode(value);
            List<Object> entries = byAddedHash.get(hash);
            int index = indexOf(entries, value);
            if (index < 0) {
                return false;
            }
            entries.remove(index);
            if (entries.isEmpty()) {
                byAddedHash.remove(hash);
            }
            size--;
            return true;
        }

        @Override
        public Iterator<Object> iterator() {
            return byAddedHash.values().stream().flatMap(List::stream).toList().iterator();
        }

        @Override
        public int size() {
            return size;
        }
    }

    private static final class ResolutionTooLarge extends RuntimeException {
        private ResolutionTooLarge() {
            super(null, null, false, false);
        }
    }

    /**
     * swagger-parser looks a referenced document up here before reading it, so a document it would read is read
     * here instead, after the same {@code $id} search it makes first.
     */
    private static final class LoadingIdsCache extends LinkedHashMap<String, String> {
        private final transient DereferencerContext context;
        private final transient OpenAPI31ResolutionBudget budget;
        private boolean searchingIds;

        private LoadingIdsCache(DereferencerContext context, OpenAPI31ResolutionBudget budget) {
            this.context = context;
            this.budget = budget;
        }

        @Override
        public boolean containsKey(Object key) {
            if (super.containsKey(key)) {
                return true;
            }
            if (!(key instanceof String) || searchingIds) {
                return false;
            }
            if (budget.exceeded || budget.outOfCpuTime(budget.cpu.passedNow())) {
                // the spec is refused, so neither search nor read
                put((String) key, "{");
                return true;
            }
            searchingIds = true;
            try {
                new TimedIdSearch(context, budget).traverse(context.getOpenApi(), null);
            } catch (Exception ignored) {
                // swagger-parser ignores a failed $id search the same way, and goes on to read the document; a search
                // stopped for CPU time leaves the spec refused, so the document is not read
            } finally {
                searchingIds = false;
            }
            if (!super.containsKey(key)) {
                put((String) key, read((String) key));
            }
            return true;
        }

        private String read(String uri) {
            if (budget.exceeded) {
                return "{";
            }
            ReferenceVisitor visitor = new ReferenceVisitor(new Reference().uri(uri), new OpenAPI31Traverser(context), new HashSet<>(), new HashMap<>(), context);
            String content;
            try {
                content = visitor.readURI(uri, context.getAuths(), null);
            } catch (Exception unreadable) {
                content = null;
            }
            if (isBlank(content)) {
                // unparseable, so swagger-parser reports the reference as unresolved, as it would a document it cannot read
                return "{";
            }
            JsonNode tree;
            OpenAPIYamlCheck.Expansion expansion;
            try {
                expansion = OpenAPIYamlCheck.check(content, budget.limits);
                tree = visitor.deserializeIntoTree(content);
            } catch (OpenAPISpecTooLargeException tooLarge) {
                budget.refuse(tooLarge);
                return "{";
            } catch (Exception unparseable) {
                // past SnakeYAML's alias limit swagger-parser leaves the reference unresolved, which "{" does without a message
                // checkMessages would refuse; on any other failure swagger-parser parses the text again and fails as before
                return OpenAPIYamlCheck.isPastAliasLimit(unparseable.getMessage()) ? "{" : content;
            }
            if (tree == null) {
                return "{";
            }
            // only a document that parses adds to the spec's size
            if (!uri.equals(context.getRootUri())) {
                // each read keeps its own tree, so it raises the objects limit; the base of what the documents' aliases may
                // add together counts each content once, and what its aliases add counts every read
                budget.allow(content.length());
                boolean first = budget.documents == null || budget.documents.firstContent(content);
                if (first && budget.documents != null) {
                    budget.documents.countDocument(content.length());
                }
                if (budget.documents != null) {
                    try {
                        budget.documents.countExpansion(first ? expansion : expansion.reread());
                    } catch (OpenAPISpecTooLargeException tooLarge) {
                        budget.refuse(tooLarge);
                        return "{";
                    }
                }
            }
            // not through fragmentCharacters, whose cache would keep every read's tree until the parse ends
            if (!budget.chargeKept(writtenCharacters(tree))) {
                return "{";
            }
            try {
                return Json31.mapper().writeValueAsString(tree);
            } catch (JsonProcessingException jsonProcessingException) {
                return "{";
            }
        }
    }

    /**
     * swagger-parser's {@code $id} search, which checks the load's CPU time at each object it visits, and at each copy
     * it takes, and stops once that is used up: one search walks, hashes and copies the whole spec as resolved so far,
     * so it can take seconds by itself. Otherwise it searches exactly as swagger-parser's does.
     */
    private static final class TimedIdSearch extends IdsTraverser {
        private final transient OpenAPI31ResolutionBudget budget;

        private TimedIdSearch(DereferencerContext context, OpenAPI31ResolutionBudget budget) {
            super(context);
            this.budget = budget;
            this.visiting = new TimedVisits(this);
        }

        private void stopIfOutOfCpuTime() {
            if (budget.outOfCpuTime()) {
                throw new ResolutionTooLarge();
            }
        }

        @Override
        public <T> T deepcopy(T entity, Class<T> clazz) {
            stopIfOutOfCpuTime();
            return super.deepcopy(entity, clazz);
        }
    }

    private static final class TimedVisits extends HashSet<Object> {
        private final transient TimedIdSearch search;

        private TimedVisits(TimedIdSearch search) {
            this.search = search;
        }

        @Override
        public boolean contains(Object value) {
            search.stopIfOutOfCpuTime();
            return super.contains(value);
        }
    }

    /**
     * Adds {@link #SCHEMA_WORK_CHARACTERS} to what its writer counts for each schema object written.
     */
    private static final class SchemaWeightingGenerator extends JsonGeneratorDelegate {
        private final CountingWriter counter;

        private SchemaWeightingGenerator(JsonGenerator generator, CountingWriter counter) {
            super(generator, false);
            this.counter = counter;
        }

        @Override
        public void writeStartObject(Object forValue) throws IOException {
            if (forValue instanceof Schema) {
                counter.addWeight(SCHEMA_WORK_CHARACTERS);
            }
            delegate.writeStartObject(forValue);
        }

        @Override
        public void writeStartObject(Object forValue, int size) throws IOException {
            if (forValue instanceof Schema) {
                counter.addWeight(SCHEMA_WORK_CHARACTERS);
            }
            delegate.writeStartObject(forValue, size);
        }
    }

    /**
     * Adds to what its writer counts the weight the YAML check gives each copied name, and each copied object and
     * array beyond its two brackets; an array's values are not weighted, as a list of small values takes little heap.
     */
    private static final class CopyWeightingGenerator extends JsonGeneratorDelegate {
        private static final long COLLECTION_EXTRA = OpenAPIYamlCheck.COPIED_COLLECTION_CHARACTERS - 2 * OpenAPIYamlCheck.COPIED_CHARACTER_WEIGHT;
        private static final long NAME = OpenAPIYamlCheck.COPIED_SCALAR_CHARACTERS;
        private final CountingWriter counter;

        private CopyWeightingGenerator(JsonGenerator generator, CountingWriter counter) {
            super(generator, false);
            this.counter = counter;
        }

        @Override
        public void writeStartObject() throws IOException {
            counter.addWeight(COLLECTION_EXTRA);
            delegate.writeStartObject();
        }

        @Override
        public void writeStartObject(Object forValue) throws IOException {
            counter.addWeight(COLLECTION_EXTRA);
            delegate.writeStartObject(forValue);
        }

        @Override
        public void writeStartObject(Object forValue, int size) throws IOException {
            counter.addWeight(COLLECTION_EXTRA);
            delegate.writeStartObject(forValue, size);
        }

        @Override
        public void writeStartArray() throws IOException {
            counter.addWeight(COLLECTION_EXTRA);
            delegate.writeStartArray();
        }

        @Override
        public void writeStartArray(int size) throws IOException {
            counter.addWeight(COLLECTION_EXTRA);
            delegate.writeStartArray(size);
        }

        @Override
        public void writeStartArray(Object forValue) throws IOException {
            counter.addWeight(COLLECTION_EXTRA);
            delegate.writeStartArray(forValue);
        }

        @Override
        public void writeStartArray(Object forValue, int size) throws IOException {
            counter.addWeight(COLLECTION_EXTRA);
            delegate.writeStartArray(forValue, size);
        }

        @Override
        public void writeArray(int[] array, int offset, int length) throws IOException {
            counter.addWeight(COLLECTION_EXTRA);
            delegate.writeArray(array, offset, length);
        }

        @Override
        public void writeArray(long[] array, int offset, int length) throws IOException {
            counter.addWeight(COLLECTION_EXTRA);
            delegate.writeArray(array, offset, length);
        }

        @Override
        public void writeArray(double[] array, int offset, int length) throws IOException {
            counter.addWeight(COLLECTION_EXTRA);
            delegate.writeArray(array, offset, length);
        }

        @Override
        public void writeArray(String[] array, int offset, int length) throws IOException {
            counter.addWeight(COLLECTION_EXTRA);
            delegate.writeArray(array, offset, length);
        }

        @Override
        public void writeFieldName(String name) throws IOException {
            counter.addWeight(NAME);
            delegate.writeFieldName(name);
        }

        @Override
        public void writeFieldName(SerializableString name) throws IOException {
            counter.addWeight(NAME);
            delegate.writeFieldName(name);
        }
    }

    private static final class CountingWriter extends Writer {
        private final long cap;
        private final long characterWeight;
        private long count;

        private CountingWriter(long cap) {
            this(cap, 1);
        }

        private CountingWriter(long cap, long characterWeight) {
            this.cap = cap;
            this.characterWeight = characterWeight;
        }

        @Override
        public void write(char[] buffer, int offset, int length) {
            add(length);
            if (characterWeight > 1) {
                for (int i = offset; i < offset + length; i++) {
                    addWide(buffer[i]);
                }
            }
        }

        @Override
        public void write(String string, int offset, int length) {
            add(length);
            if (characterWeight > 1) {
                for (int i = offset; i < offset + length; i++) {
                    addWide(string.charAt(i));
                }
            }
        }

        @Override
        public void write(int character) {
            add(1);
            if (characterWeight > 1) {
                addWide((char) character);
            }
        }

        private void add(int length) {
            addWeight(characterWeight * length);
        }

        // a character above U+00FF takes two bytes rather than one, counted as OpenAPIYamlCheck.copiedLength counts it
        private void addWide(char character) {
            if (character > 0xFF) {
                addWeight(characterWeight);
            }
        }

        private void addWeight(long weight) {
            count += weight;
            if (count > cap) {
                throw new ResolutionTooLarge();
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }
}
