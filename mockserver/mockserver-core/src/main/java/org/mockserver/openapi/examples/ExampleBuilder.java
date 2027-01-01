/*
 *  Copyright 2017 SmartBear Software
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.mockserver.openapi.examples;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.util.Json;
import io.swagger.v3.oas.models.media.*;
import org.apache.commons.lang3.StringUtils;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.openapi.examples.models.*;
import org.slf4j.event.Level;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.Charset;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.time.OffsetDateTime;
import java.util.*;

import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * See: https://github.com/swagger-api/swagger-inflector
 */
@SuppressWarnings("rawtypes")
public class ExampleBuilder {
    private static final MockServerLogger MOCK_SERVER_LOGGER = new MockServerLogger(ExampleBuilder.class);

    public static final String SAMPLE_EMAIL_PROPERTY_VALUE = "some_email@mockserver.com";
    public static final String SAMPLE_UUID_PROPERTY_VALUE = "3fa85f64-5717-4562-b3fc-2c963f66afa6";
    public static final String SAMPLE_STRING_PROPERTY_VALUE = "some_string_value";
    public static final int SAMPLE_INT_PROPERTY_VALUE = 0;
    public static final int SAMPLE_LONG_PROPERTY_VALUE = 0;
    public static final int SAMPLE_BASE_INTEGER_PROPERTY_VALUE = 0;
    public static final float SAMPLE_FLOAT_PROPERTY_VALUE = 1.1f;
    public static final double SAMPLE_DOUBLE_PROPERTY_VALUE = 1.1;
    public static final boolean SAMPLE_BOOLEAN_PROPERTY_VALUE = true;
    public static final String SAMPLE_BYTE_PROPERTY_VALUE = "c29tZV9ieXRlX3ZhbHVl";
    public static final String SAMPLE_DATE_PROPERTY_VALUE = "2018-11-13";
    public static final String SAMPLE_TIME_PROPERTY_VALUE = "20:20:39+00:00";
    public static final String SAMPLE_DATETIME_PROPERTY_VALUE = SAMPLE_DATE_PROPERTY_VALUE + "T" + SAMPLE_TIME_PROPERTY_VALUE;
    public static final double SAMPLE_DECIMAL_PROPERTY_VALUE = 1.5;
    public static final String SAMPLE_URI_PROPERTY_VALUE = "https://www.mockserver.com";
    public static final String SAMPLE_HOSTNAME_PROPERTY_VALUE = "www.mockserver.com";
    // the documentation ranges of RFC 5737 and RFC 3849
    public static final String SAMPLE_IPV4_PROPERTY_VALUE = "192.0.2.1";
    public static final String SAMPLE_IPV6_PROPERTY_VALUE = "2001:db8::1";

    /**
     * Carries a JSON Schema {@code const} through the OpenAPI 3.0 parser, which drops {@code const}; a
     * schema with this extension is treated as having that {@code const}, {@code null} included.
     */
    public static final String CONST_EXTENSION = "x-mockserver-const";

    /**
     * Holds the {@code enum} of an OpenAPI 3.0 {@code allOf}, which swagger-parser drops when it merges the
     * {@code allOf} into one schema; an example uses these members, while matching keeps the merged schema.
     */
    public static final String ENUM_EXTENSION = "x-mockserver-enum";

    /**
     * The direction an example is generated for. Controls {@code readOnly}/{@code writeOnly} filtering:
     * {@code readOnly} properties are excluded from {@link #REQUEST} examples and {@code writeOnly}
     * properties are excluded from {@link #RESPONSE} examples, per the OpenAPI specification. When the
     * direction is {@link #UNSPECIFIED} no filtering is applied (the historic behaviour).
     */
    public enum Direction {
        REQUEST,
        RESPONSE,
        UNSPECIFIED
    }

    public static Example fromSchema(Schema<?> property, Map<String, Schema> definitions) {
        return fromSchema(property, definitions, null, Direction.UNSPECIFIED);
    }

    public static Example fromSchema(Schema<?> property, Map<String, Schema> definitions, GenerationOptions generationOptions) {
        return fromSchema(property, definitions, generationOptions, Direction.UNSPECIFIED);
    }

    /**
     * Builds an example from a schema, optionally honouring per-run {@link GenerationOptions}
     * (a caller-chosen seed for reproducible realistic values and per-field value overrides) and a
     * {@link Direction} that drives {@code readOnly}/{@code writeOnly} property filtering.
     * When {@code generationOptions} is {@code null} behaviour is identical to the historic
     * two-arg overload (fixed seed 42, no overrides); when {@code direction} is {@link Direction#UNSPECIFIED}
     * no {@code readOnly}/{@code writeOnly} filtering is applied.
     */
    public static Example fromSchema(Schema<?> property, Map<String, Schema> definitions, GenerationOptions generationOptions, Direction direction) {
        return fromSchema(property, definitions, generationOptions, direction, null);
    }

    /**
     * As {@link #fromSchema(Schema, Map, GenerationOptions, Direction)} but resolving the
     * {@code generateRealisticExampleValues} default from a caller-supplied {@link Configuration}
     * instance rather than the static {@link ConfigurationProperties} store.
     * <p>
     * This matters because {@code PUT /mockserver/configuration} (and any programmatic
     * {@code configuration.generateRealisticExampleValues(...)}) writes only the {@link Configuration}
     * instance — it never writes the static store. A {@code null} {@code configuration} keeps the
     * historic static-store behaviour, and {@link Configuration} itself falls back to the static store
     * when the property is unset, so a value set via system property / {@code ConfigurationProperties}
     * is still honoured either way.
     */
    public static Example fromSchema(Schema<?> property, Map<String, Schema> definitions, GenerationOptions generationOptions, Direction direction, Configuration configuration) {
        SampleDataGenerator generator = generator(generationOptions, configuration);
        // a fresh budget per run bounds the generated example's size; see GenerationBudget. The run is
        // single-threaded and processedModels must accept null: a $ref whose model yields no example is
        // recorded as processed-with-no-example, which alreadyProcessedRefExample and the cycle guard rely on
        GenerationOptions run = GenerationOptions.forRun(generationOptions);
        try {
            return fromProperty(null, property, definitions, new HashMap<>(), new HashSet<>(), new StringBuilder(), generator, run, direction);
        } finally {
            run.endRun();
        }
    }

    /**
     * As {@link #fromSchema(Schema, Map, GenerationOptions, Direction, Configuration)} for a JSON body: when that gives
     * no example, the {@link #minimalObject} of the schema, such as {@code {}} for a bare {@code type: object}.
     */
    public static Example fromBodySchema(Schema<?> schema, Map<String, Schema> definitions, GenerationOptions generationOptions, Direction direction, Configuration configuration) {
        GenerationBudget importTotal = generationOptions != null ? generationOptions.getImportTotal() : null;
        long importNodesBefore = importTotal != null ? importTotal.getNodes() : 0;
        long importCharactersBefore = importTotal != null ? importTotal.getCharacters() : 0;
        Example example = fromSchema(schema, definitions, generationOptions, direction, configuration);
        if (example == null) {
            return minimalObject(schema, definitions, generationOptions, direction, configuration);
        }
        if (!breaksObjectBounds(schema, definitions, example)) {
            return example;
        }
        if (importTotal != null) {
            importTotal.release(importTotal.getNodes() - importNodesBefore, importTotal.getCharacters() - importCharactersBefore);
        }
        return minimalObject(schema, definitions, generationOptions, direction, configuration);
    }

    /**
     * @return whether {@code example} is an object that lacks a {@code required} property, or has fewer properties
     * than {@code minProperties}, of a schema {@link #minimalObject} applies to, so the minimal object, or no body
     * when there is none, should replace it
     */
    public static boolean breaksObjectBounds(Schema<?> schema, Map<String, Schema> definitions, Example example) {
        Schema<?> resolved = referencedSchema(schema, definitions);
        if (!(example instanceof ObjectExample object) || !onlyAnObject(resolved)) {
            return false;
        }
        return (resolved.getRequired() != null && !object.keySet().containsAll(resolved.getRequired()))
            || (resolved.getMinProperties() != null && object.keySet().size() < resolved.getMinProperties());
    }

    /**
     * As {@link #minimalObject(Schema, Map, GenerationOptions, Direction, Configuration)} with no {@code readOnly} or
     * {@code writeOnly} filtering and the static default for realistic values.
     */
    public static ObjectExample minimalObject(Schema<?> schema, Map<String, Schema> definitions, GenerationOptions generationOptions) {
        return minimalObject(schema, definitions, generationOptions, Direction.UNSPECIFIED, null);
    }

    /**
     * @return for a schema that is only an object, such as a bare {@code type: object}, the smallest object with its
     * {@code required} properties and {@code minProperties}, each valued {@code {}}, or, when
     * {@code additionalProperties} is a schema, a value generated from it, or {@code {}} when it generates none but
     * allows an empty object; {@code null} for any other schema, when {@code additionalProperties: false} leaves no
     * name to use, when a value cannot be made, or when {@code maxProperties} or what is left of the run's budget has
     * no room for them
     */
    public static ObjectExample minimalObject(Schema<?> schema, Map<String, Schema> definitions, GenerationOptions generationOptions, Direction direction, Configuration configuration) {
        Schema<?> resolved = referencedSchema(schema, definitions);
        if (!onlyAnObject(resolved)) {
            return null;
        }
        Set<String> names = new LinkedHashSet<>(resolved.getRequired() != null ? resolved.getRequired() : List.of());
        int size = Math.max(names.size(), resolved.getMinProperties() != null ? resolved.getMinProperties() : 0);
        if (resolved.getMaxProperties() != null && size > resolved.getMaxProperties()) {
            return null;
        }
        Object additionalProperties = additionalProperties(resolved);
        if (size > 0 && Boolean.FALSE.equals(additionalProperties)) {
            // no properties are declared, so no name is allowed
            return null;
        }
        Schema<?> valueSchema = additionalProperties instanceof Schema<?> additional ? additional : null;
        GenerationOptions run = GenerationOptions.forRun(generationOptions);
        try {
            GenerationBudget budget = run.getBudget();
            GenerationBudget importTotal = run.getImportTotal();
            // the object and one value per property, and every name's characters, checked before any name is built
            long nodes = size + 1L;
            long characters = nameCharacters(names, size);
            if (!fits(budget, nodes, characters) || (importTotal != null && !fits(importTotal, nodes, characters))) {
                return null;
            }
            for (int i = 1; names.size() < size; i++) {
                names.add(ADDITIONAL_PROP + i);
            }
            // a generated value counts its own nodes
            budget.countNodes(valueSchema == null ? nodes : 1);
            budget.countCharacters(characters);
            SampleDataGenerator generator = valueSchema == null ? null : generator(generationOptions, configuration);
            ObjectExample object = new ObjectExample();
            for (String name : names) {
                Example value = valueSchema == null ? new ObjectExample() : additionalPropertyValue(name, valueSchema, definitions, generator, run, direction);
                if (value == null) {
                    budget.release(budget.getNodes(), budget.getCharacters());
                    return null;
                }
                if (valueSchema == null) {
                    value.setName(name);
                }
                object.put(name, value);
            }
            return object;
        } finally {
            run.endRun();
        }
    }

    /**
     * @return a value for property {@code name} generated from the {@code additionalProperties} schema, {@code {}} when
     * it generates none but allows an empty object, or {@code null} when neither gives a value the schema accepts
     */
    private static Example additionalPropertyValue(String name, Schema<?> valueSchema, Map<String, Schema> definitions, SampleDataGenerator generator, GenerationOptions run, Direction direction) {
        Example value = fromProperty(name, valueSchema, definitions, new HashMap<>(), new HashSet<>(), new StringBuilder(), generator, run, direction);
        if (value == null) {
            if (!acceptsAnEmptyObject(referencedSchema(valueSchema, definitions))) {
                return null;
            }
            value = new ObjectExample();
            value.setName(name);
        }
        return breaksObjectBounds(valueSchema, definitions, value) ? null : value;
    }

    /** @return the schema's {@code additionalProperties}, with an OpenAPI 3.1 boolean schema read as its boolean */
    private static Object additionalProperties(Schema<?> schema) {
        Object additionalProperties = schema.getAdditionalProperties();
        return additionalProperties instanceof Schema<?> additional && additional.getBooleanSchemaValue() != null ? additional.getBooleanSchemaValue() : additionalProperties;
    }

    private static SampleDataGenerator generator(GenerationOptions generationOptions, Configuration configuration) {
        // An explicit per-run choice on the options wins; otherwise defer to the configuration
        // default. Reading the configuration only as a fallback (rather than unconditionally here) lets
        // callers and tests drive realistic generation deterministically without mutating shared state.
        boolean realisticValues = (generationOptions != null && generationOptions.getRealisticValues() != null)
            ? generationOptions.getRealisticValues()
            : (configuration != null ? configuration.generateRealisticExampleValues() : ConfigurationProperties.generateRealisticExampleValues());
        if (!realisticValues) {
            return null;
        }
        return generationOptions != null && generationOptions.getSeed() != null ? new SampleDataGenerator(generationOptions.getSeed()) : new SampleDataGenerator();
    }

    private static final String ADDITIONAL_PROP = "additionalProp";

    /**
     * @return the characters of the names {@link #minimalObject} gives, without building them: the {@code required}
     * names, then {@code additionalProp1}, {@code additionalProp2} and so on, skipping each one already required,
     * until there are {@code size} names; the work grows with the number of required names, not with {@code size}
     */
    private static long nameCharacters(Set<String> required, int size) {
        long characters = 0;
        List<Long> taken = new ArrayList<>();
        for (String name : required) {
            characters += name.length();
            long index = additionalPropIndex(name);
            if (index > 0) {
                taken.add(index);
            }
        }
        Collections.sort(taken);
        long generated = size - required.size();
        long last = generated;
        long takenDigits = 0;
        for (long index : taken) {
            if (index > last) {
                break;
            }
            last++;
            takenDigits += Long.toString(index).length();
        }
        return characters + ADDITIONAL_PROP.length() * generated + digitsOfOneTo(last) - takenDigits;
    }

    /**
     * @return {@code n} when {@code name} is exactly the generated name {@code additionalProp<n>}, else 0; an index of
     * more than 18 digits is never reached, because {@code size} and the required names are each fewer than 2^31
     */
    private static long additionalPropIndex(String name) {
        int digits = name.length() - ADDITIONAL_PROP.length();
        if (!name.startsWith(ADDITIONAL_PROP) || digits < 1 || digits > 18 || name.charAt(ADDITIONAL_PROP.length()) == '0') {
            return 0;
        }
        long index = 0;
        for (int i = ADDITIONAL_PROP.length(); i < name.length(); i++) {
            char digit = name.charAt(i);
            if (digit < '0' || digit > '9') {
                return 0;
            }
            index = index * 10 + (digit - '0');
        }
        return index;
    }

    /** @return how many digits the numbers 1 to {@code n} have together */
    private static long digitsOfOneTo(long n) {
        long digits = 0;
        for (long low = 1, width = 1; low <= n; low *= 10, width++) {
            digits += (Math.min(n, low * 10 - 1) - low + 1) * width;
        }
        return digits;
    }

    private static boolean fits(GenerationBudget budget, long nodes, long characters) {
        return nodes <= budget.getMaxNodes() - budget.getNodes() && characters <= budget.getMaxCharacters() - budget.getCharacters();
    }

    /**
     * @return whether the schema is an object with no properties, no example and nothing else, such as a
     * combinator, {@code not}, {@code enum}, {@code const} or a pattern for other properties' names, that a minimal
     * object could break; its {@code additionalProperties} may be anything, which decides the minimal object's values
     */
    private static boolean onlyAnObject(Schema<?> schema) {
        return schema != null && schema.getExample() == null && (schema.getProperties() == null || schema.getProperties().isEmpty())
            && isObjectType(schema) && noKeywordAMinimalObjectCouldBreak(schema);
    }

    /**
     * @return whether the empty object {@code {}} is valid against the schema: one of any type or of type object,
     * with no {@code required}, {@code minProperties} or keyword {@link #onlyAnObject} cannot reason about
     */
    private static boolean acceptsAnEmptyObject(Schema<?> schema) {
        boolean untyped = schema != null && schema.getType() == null && (schema.getTypes() == null || schema.getTypes().isEmpty());
        return schema != null && (untyped || isObjectType(schema)) && noKeywordAMinimalObjectCouldBreak(schema)
            && (schema.getRequired() == null || schema.getRequired().isEmpty()) && (schema.getMinProperties() == null || schema.getMinProperties() <= 0);
    }

    private static boolean isObjectType(Schema<?> schema) {
        return schema instanceof ObjectSchema || schema instanceof MapSchema || "object".equals(schema.getType()) || (schema.getTypes() != null && schema.getTypes().contains("object"));
    }

    private static boolean noKeywordAMinimalObjectCouldBreak(Schema<?> schema) {
        List<?> enumMembers = enumMembers(schema);
        return !(schema instanceof ComposedSchema) && schema.getBooleanSchemaValue() == null
            && schema.getPatternProperties() == null && schema.getUnevaluatedProperties() == null
            && schema.getAllOf() == null && schema.getAnyOf() == null && schema.getOneOf() == null && schema.getNot() == null
            && schema.getIf() == null && schema.getPropertyNames() == null && schema.getDependentRequired() == null && schema.getDependentSchemas() == null
            && (enumMembers == null || enumMembers.isEmpty()) && constValue(schema) == null;
    }

    public static Example fromProperty(String name, Schema<?> property, Map<String, Schema> definitions, Map<String, Example> processedModels, Set<String> modelsStartedProcessing, StringBuilder location) {
        return fromProperty(name, property, definitions, processedModels, modelsStartedProcessing, location, null, null, Direction.UNSPECIFIED);
    }

    private static Example fromProperty(String name, Schema<?> property, Map<String, Schema> definitions, Map<String, Example> processedModels, Set<String> modelsStartedProcessing, StringBuilder location, SampleDataGenerator generator) {
        return fromProperty(name, property, definitions, processedModels, modelsStartedProcessing, location, generator, null, Direction.UNSPECIFIED);
    }

    private static Example fromProperty(String name, Schema<?> property, Map<String, Schema> definitions, Map<String, Example> processedModels, Set<String> modelsStartedProcessing, StringBuilder location, SampleDataGenerator generator, GenerationOptions generationOptions, Direction direction) {
        if (generationOptions == null || generationOptions.getBudget() == null) {
            GenerationOptions run = GenerationOptions.forRun(generationOptions);
            try {
                return fromProperty(name, property, definitions, processedModels, modelsStartedProcessing, location, generator, run, direction);
            } finally {
                run.endRun();
            }
        }
        // extend the location in place and restore it on return: copying it per value made the heap
        // grow with nesting depth times path length when property names are long
        int parentLocationLength = location.length();
        if (isNotBlank(name)) {
            location.append(name).append(".");
        }
        try {
            return fromPropertyAtLocation(name, property, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
        } finally {
            location.setLength(parentLocationLength);
        }
    }

    private static Example fromPropertyAtLocation(String name, Schema<?> property, Map<String, Schema> definitions, Map<String, Example> processedModels, Set<String> modelsStartedProcessing, StringBuilder location, SampleDataGenerator generator, GenerationOptions generationOptions, Direction direction) {
        // a false schema, such as items: false, allows no value, nor does an object that requires a false property
        if (property == null || isFalseSchema(property) || requiresAFalseProperty(property)) {
            return null;
        }
        GenerationBudget budget = generationOptions.getBudget();
        budget.countNode();

        // Per-field override by leaf property name — pins a fixed value for every property with this
        // name, at any nesting depth. An author-declared schema example still wins (handled below).
        if (property.getExample() == null && generationOptions.hasOverrideFor(name)) {
            Example overrideExample = overrideToExample(generationOptions.getOverride(name));
            if (overrideExample != null) {
                countStringCharacters(overrideExample, budget);
                if (name != null) {
                    overrideExample.setName(name);
                }
                return overrideExample;
            }
        }

        // name = null;
        String namespace = null;
        String prefix = null;
        Boolean attribute = false;
        boolean wrapped = false;

        if (property.getXml() != null) {
            XML xml = property.getXml();
            name = xml.getName();
            namespace = xml.getNamespace();
            prefix = xml.getPrefix();
            attribute = xml.getAttribute();
            wrapped = xml.getWrapped() != null ? xml.getWrapped() : false;
            budget.countCharacters(lengthOf(name) + lengthOf(namespace) + lengthOf(prefix));
        }

        Example output = null;

        Object example = normalizeFlattenedExample(property.getExample(), property);
        // the example as written is already in the parsed spec; only a reuse of the schema copies it
        boolean chargeAuthorExample = example != null && budget.isRepeatUse(property);
        Object constValue = example == null && property.get$ref() == null ? constValue(property) : null;
        List<?> enumMembers = enumMembers(property);
        boolean enumValue = example == null && property.get$ref() == null && constValue == null && enumMembers != null && !enumMembers.isEmpty();
        long generatedNodesBefore = budget.getNodes();
        long generatedCharactersBefore = budget.getCharacters();
        Schema<?> scalarMember;

        if (property.get$ref() != null) {
            String ref = property.get$ref();
            ref = ref.substring(ref.lastIndexOf("/") + 1);
            if (modelsStartedProcessing.contains(ref) && !processedModels.containsKey(ref)) {
                if (MOCK_SERVER_LOGGER.isEnabledForInstance(Level.INFO)) {
                    MOCK_SERVER_LOGGER.logEvent(
                        new LogEntry()
                            .setMessageFormat("unable to create example for{}due to forward reference or circular reference")
                            .setArguments(StringUtils.substringBeforeLast(location.toString(), "."))
                    );
                }
                return null;
            }
            modelsStartedProcessing.add(ref);
            if (processedModels.containsKey(ref)) {
                // return some sort of example
                output = alreadyProcessedRefExample(ref, definitions, processedModels);
                // the cached example is shared, not copied, but it is serialised again here
                budget.chargeReferenceReuse(ref);
            } else if (definitions != null) {
                Schema<?> model = definitions.get(ref);
                if (model != null) {
                    long nodesBefore = budget.getNodes();
                    long charactersBefore = budget.getCharacters();
                    // resolve the referenced model under the CURRENT property name (the property key /
                    // array context / xml.name held in `name`), NOT the bare schema ref name. A schema
                    // component name (e.g. "Node") is not an XML element name; using it caused a recursive
                    // $ref that the parser could not inline (e.g. Tree{children:[$ref Tree]}) to render
                    // <Tree>/<Node> elements instead of the property name <children>/<next>. The $ref cache
                    // is keyed by the ref STRING below, so this does not affect cycle detection.
                    output = fromProperty(name, model, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                    processedModels.put(ref, output);
                    budget.recordReferenceCost(ref, nodesBefore, charactersBefore);
                }
            }
        } else if (property instanceof EmailSchema emailSchema) {
            if (example != null) {
                output = new StringExample(example.toString());
            } else {
                String defaultValue = emailSchema.getDefault();

                if (defaultValue == null) {
                    defaultValue = firstNonNull(emailSchema.getEnum());
                }

                output = new StringExample(defaultValue == null ? constrainedFormatValue(property, generator != null ? generator.email() : SAMPLE_EMAIL_PROPERTY_VALUE, generator, generationOptions) : defaultValue);
            }
        } else if (property instanceof UUIDSchema uuidSchema) {
            if (example != null) {
                output = new StringExample(example.toString());
            } else {
                UUID defaultValue = uuidSchema.getDefault();

                if (defaultValue == null) {
                    defaultValue = firstNonNull(uuidSchema.getEnum());
                }

                output = new StringExample(defaultValue == null ? constrainedFormatValue(property, generator != null ? generator.uuid() : SAMPLE_UUID_PROPERTY_VALUE, generator, generationOptions) : defaultValue.toString());
            }
        } else if (property instanceof ByteArraySchema) {
            if (example != null) {
                output = new StringExample(example.toString());
            } else {
                output = new StringExample(generator != null ? generator.byteString() : SAMPLE_BYTE_PROPERTY_VALUE);
            }
        } else if (property instanceof StringSchema stringSchema) {
            if (example != null) {
                output = new StringExample(example.toString());
            } else {
                String defaultValue = stringSchema.getDefault();

                if (defaultValue == null) {
                    defaultValue = firstNonNull(stringSchema.getEnum());
                }

                if (defaultValue == null) {
                    // honour a pattern (regex) or time format before any generic generation, even when
                    // the realistic-values flag is off, so constrained fields produce valid example data
                    output = constrainedStringExample(stringSchema, generator, generationOptions, null);
                    if (output == null) {
                        String format = stringSchema.getFormat();
                        String value;
                        if (generator != null) {
                            if ("uri".equals(format) || "url".equals(format)) {
                                value = generator.uri();
                            } else if ("hostname".equals(format)) {
                                value = generator.hostname();
                            } else if ("ipv4".equals(format)) {
                                value = generator.ipv4();
                            } else if ("ipv6".equals(format)) {
                                value = generator.ipv6();
                            } else {
                                value = generator.stringWithConstraints(stringSchema.getMinLength(), stringSchema.getMaxLength(), budget.remainingCharacters());
                            }
                        } else {
                            String formatSample = ExampleConstraints.formatSample(format);
                            value = formatSample != null ? formatSample : SAMPLE_STRING_PROPERTY_VALUE;
                        }
                        output = new StringExample(ExampleConstraints.fitLength(value, format, stringSchema.getMinLength(), stringSchema.getMaxLength(), budget));
                    }
                } else {
                    output = new StringExample(defaultValue);
                }
            }
        } else if (property instanceof PasswordSchema passwordSchema) {
            if (example != null) {
                output = new StringExample(example.toString());
            } else {
                String defaultValue = passwordSchema.getDefault();

                if (defaultValue == null) {
                    defaultValue = firstNonNull(passwordSchema.getEnum());
                }

                output = new StringExample(defaultValue == null ? ExampleConstraints.fitLength(generator != null ? generator.password() : SAMPLE_STRING_PROPERTY_VALUE, "password", property.getMinLength(), property.getMaxLength(), budget) : defaultValue);
            }
        } else if (property instanceof IntegerSchema integerSchema) {
            if (example != null) {
                try {
                    if (property.getFormat() != null) {
                        if (property.getFormat().equals("int32")) {
                            output = new IntegerExample(Integer.parseInt(example.toString()));
                        } else if (property.getFormat().equals("int64")) {
                            output = new LongExample(Long.parseLong(example.toString()));
                        }
                    } else {
                        // no format: an author example may exceed the int range (e.g. 3000000000) — fall
                        // back to Long, then BigInteger, so a valid author example is preserved rather
                        // than silently swallowed and replaced by a generated/sample value
                        try {
                            output = new IntegerExample(Integer.parseInt(example.toString()));
                        } catch (NumberFormatException tooLargeForInt) {
                            try {
                                output = new LongExample(Long.parseLong(example.toString()));
                            } catch (NumberFormatException tooLargeForLong) {
                                output = new BigIntegerExample(new BigInteger(example.toString()));
                            }
                        }
                    }
                } catch (NumberFormatException ignored) {
                }
            }

            if (output == null) {
                Number defaultValue = integerSchema.getDefault();

                if (defaultValue == null) {
                    defaultValue = firstNonNull(integerSchema.getEnum());
                }
                BigDecimal intMin = effectiveMinimum(property, INTEGER_STEP);
                BigDecimal intMax = effectiveMaximum(property, INTEGER_STEP);
                if (property.getFormat() != null) {
                    if (property.getFormat().equals("int32")) {
                        output = new IntegerExample(defaultValue == null ? intMultipleOf(property, generator != null ? generator.integer(intMin, intMax) : intSampleWithin(intMin, intMax, SAMPLE_INT_PROPERTY_VALUE), intMin, intMax) : defaultValue.intValue());
                    } else if (property.getFormat().equals("int64")) {
                        output = new LongExample(defaultValue == null ? longMultipleOf(property, generator != null ? generator.longValue(intMin, intMax) : longSampleWithin(intMin, intMax, SAMPLE_LONG_PROPERTY_VALUE), intMin, intMax) : defaultValue.longValue());
                    }
                } else {
                    // no format: honour an explicit default/enum value before falling back to the
                    // generator/sample (mirrors the int32/int64 branches and generateExampleForType)
                    output = new IntegerExample(defaultValue == null ? intMultipleOf(property, generator != null ? generator.integer(intMin, intMax) : intSampleWithin(intMin, intMax, SAMPLE_BASE_INTEGER_PROPERTY_VALUE), intMin, intMax) : defaultValue.intValue());
                }
            }
        } else if (property instanceof NumberSchema numberSchema) {

            if (example != null) {
                try {
                    if (property.getFormat() != null) {
                        if (property.getFormat().equals("double")) {
                            output = new DoubleExample(Double.parseDouble(example.toString()));
                        } else if (property.getFormat().equals("float")) {
                            output = new FloatExample(Float.parseFloat(example.toString()));
                        }
                    } else {
                        output = new DecimalExample(new BigDecimal(example.toString()));
                    }
                } catch (NumberFormatException ignored) {
                }
            }

            if (output == null) {
                // a merged allOf can hold Integer members in a NumberSchema, so they are not cast to BigDecimal
                Schema<?> untyped = numberSchema;
                BigDecimal defaultValue = toBigDecimal(untyped.getDefault());

                if (defaultValue == null) {
                    defaultValue = toBigDecimal(firstNonNull(untyped.getEnum()));
                }
                BigDecimal numMin = effectiveMinimum(property, DECIMAL_STEP);
                BigDecimal numMax = effectiveMaximum(property, DECIMAL_STEP);
                if (property.getFormat() != null) {
                    if (property.getFormat().equals("double")) {
                        output = new DoubleExample(defaultValue == null ? doubleMultipleOf(property, generator != null ? generator.doubleValue(numMin, numMax) : decimalSampleWithin(numMin, numMax, BigDecimal.valueOf(SAMPLE_DOUBLE_PROPERTY_VALUE)).doubleValue(), numMin, numMax) : defaultValue.doubleValue());
                    }
                    if (property.getFormat().equals("float")) {
                        output = new FloatExample(defaultValue == null ? floatMultipleOf(property, generator != null ? generator.floatValue(numMin, numMax) : decimalSampleWithin(numMin, numMax, BigDecimal.valueOf(SAMPLE_FLOAT_PROPERTY_VALUE)).floatValue(), numMin, numMax) : defaultValue.floatValue());
                    }
                } else {
                    // no format: honour an explicit default/enum value before falling back to the
                    // generator/sample (mirrors the float/double branches and generateExampleForType)
                    output = new DecimalExample(defaultValue == null ? decimalMultipleOf(property, generator != null ? generator.decimal(numMin, numMax) : decimalSampleWithin(numMin, numMax, new BigDecimal(SAMPLE_DECIMAL_PROPERTY_VALUE)), numMin, numMax) : defaultValue);
                }
            }

        } else if (property instanceof BooleanSchema) {
            if (example != null) {
                output = new BooleanExample(Boolean.parseBoolean(example.toString()));
            } else {
                Boolean defaultValue = (Boolean) property.getDefault();
                output = new BooleanExample(defaultValue == null ? (generator != null ? generator.booleanValue() : SAMPLE_BOOLEAN_PROPERTY_VALUE) : defaultValue);
            }
        } else if (property instanceof DateSchema dateSchema) {
            DateFormat format = new SimpleDateFormat("yyyy-MM-dd");
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            if (example != null) {
                String exampleAsString = format.format(example);
                output = new StringExample(exampleAsString);
            } else {

                Date firstEnum = firstNonNull(dateSchema.getEnum());
                if (firstEnum != null) {
                    output = new StringExample(format.format(firstEnum));
                } else {
                    output = new StringExample(constrainedFormatValue(property, generator != null ? generator.dateString() : SAMPLE_DATE_PROPERTY_VALUE, generator, generationOptions));
                }
            }
        } else if (property instanceof DateTimeSchema dateTimeSchema) {
            if (example != null) {
                String exampleAsString = example.toString();
                output = new StringExample(exampleAsString);
            } else {
                OffsetDateTime firstEnum = firstNonNull(dateTimeSchema.getEnum());
                if (firstEnum != null) {
                    output = new StringExample(dateTimeText(firstEnum));
                } else {
                    output = new StringExample(constrainedFormatValue(property, generator != null ? generator.dateTimeString() : SAMPLE_DATETIME_PROPERTY_VALUE, generator, generationOptions));
                }
            }
        } else if (property instanceof ObjectSchema objectSchema) {
            if (example != null) {
                try {
                    output = Json.mapper().readValue(authorExampleJson(example, chargeAuthorExample ? budget : null), ObjectExample.class);
                } catch (IOException e) {
                    if (MOCK_SERVER_LOGGER.isEnabledForInstance(Level.INFO)) {
                        MOCK_SERVER_LOGGER.logEvent(
                            new LogEntry()
                                .setMessageFormat("unable to convert{}to JsonNode")
                                .setArguments(example)
                                .setArguments(example)
                        );
                    }
                    output = new ObjectExample();
                }
            } else {
                ObjectExample outputExample = new ObjectExample();
                outputExample.setName(property.getName());
                if (objectSchema.getProperties() != null) {
                    for (String propertyname : ExampleConstraints.propertyNames(objectSchema, objectSchema.getProperties(), direction)) {
                        Schema<?> inner = objectSchema.getProperties().get(propertyname);
                        if (omittedFromExample(inner, direction)) {
                            continue;
                        }
                        budget.countCharacters(propertyname.length());
                        Example innerExample = fromProperty(propertyname, inner, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                        outputExample.put(propertyname, innerExample);
                    }
                    output = outputExample;
                }

            }
        } else if (property instanceof ArraySchema arraySchema) {
            if (example != null) {
                try {
                    output = Json.mapper().readValue(authorExampleJson(example, chargeAuthorExample ? budget : null), ArrayExample.class);
                } catch (IOException e) {
                    if (MOCK_SERVER_LOGGER.isEnabledForInstance(Level.INFO)) {
                        MOCK_SERVER_LOGGER.logEvent(
                            new LogEntry()
                                .setMessageFormat("unable to create example for{}because unable to convert{}to JsonNode")
                                .setArguments(StringUtils.substringBeforeLast(location.toString(), "."))
                                .setArguments(example)
                        );
                    }
                    output = new ArrayExample();
                }
            } else {
                Schema<?> inner = arraySchema.getItems();
                if (inner != null) {
                    // emit minItems items (default 1 when unset) so the example satisfies an array length
                    // constraint instead of always producing a single element
                    int itemCount = arrayItemCount(arraySchema, budget);
                    ArrayExample an = new ArrayExample();
                    boolean built = itemCount == 0;
                    for (int i = 0; i < itemCount; i++) {
                        // pass a null item name (NOT the array's type, "array"): an array item's XML element name
                        // is its own xml.name when set, otherwise the array property's name, which the XML
                        // serializer applies as a fallback only when the item name is null. Baking "array" in here
                        // produced <array> item elements instead of e.g. <photoUrls>.
                        Example innerExample = fromProperty(null, inner, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                        if (innerExample != null) {
                            an.add(innerExample);
                            built = true;
                        }
                    }
                    if (built) {
                        if (Boolean.TRUE.equals(arraySchema.getUniqueItems())) {
                            UniqueItems.makeUnique(an, referencedSchema(inner, definitions), schema -> referencedSchema(schema, definitions), patternReads(generationOptions));
                        }
                        an.setName(property.getName());
                        output = an;
                    }
                }
            }
        } else if (property instanceof ComposedSchema composedSchema) {
            if (composedSchema.getAllOf() != null) {
                List<Schema> models = composedSchema.getAllOf();
                List<Example> innerExamples = new ArrayList<>();
                if (models != null) {
                    for (Schema im : models) {
                        Example innerExample = fromProperty(im.getType(), im, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                        if (innerExample != null) {
                            innerExamples.add(innerExample);
                        }
                    }
                }
                boolean hasOwnProperties = composedSchema.getProperties() != null && !composedSchema.getProperties().isEmpty();
                boolean anyObjectMember = innerExamples.stream().anyMatch(innerExample -> innerExample instanceof ObjectExample);
                if (!innerExamples.isEmpty() && !hasOwnProperties && !anyObjectMember) {
                    // allOf composed entirely of scalar (non-object) subschemas — e.g. allOf: [ $ref to a string ].
                    // Per JSON-Schema allOf semantics the resolved type is that scalar, so emit the scalar value
                    // itself rather than wrapping it in an (empty) object or array. See #2357.
                    output = innerExamples.get(0);
                } else {
                    ObjectExample ex = new ObjectExample();
                    if (composedSchema.getProperties() != null) {
                        Map<String, Schema> ownProperties = composedSchema.getProperties();
                        for (Map.Entry<String, Schema> entry : ownProperties.entrySet()) {
                            if (omittedFromExample(entry.getValue(), direction)) {
                                continue;
                            }
                            budget.countCharacters(entry.getKey().length());
                            Example propExample = fromProperty(entry.getKey(), entry.getValue(), definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                            if (propExample != null) {
                                ex.put(entry.getKey(), propExample);
                            }
                        }
                    }
                    mergeTo(ex, innerExamples);
                    output = ex;
                }
            }
            if (composedSchema.getAnyOf() != null) {
                List<Schema> models = composedSchema.getAnyOf();
                if (models != null) {
                    Example discriminated = discriminatedExample(composedSchema, models, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                    if (discriminated != null) {
                        output = discriminated;
                    } else {
                        for (Schema im : models) {
                            Example innerExample = fromProperty(property.getType(), im, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                            if (innerExample != null) {
                                output = innerExample;
                                break;
                            }
                        }
                        if (output == null) {
                            output = requiredByMemberExample(composedSchema, models, false, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                        }
                    }
                }
            }
            if (composedSchema.getOneOf() != null) {
                List<Schema> models = composedSchema.getOneOf();
                if (models != null) {
                    Example discriminated = discriminatedExample(composedSchema, models, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                    if (discriminated != null) {
                        output = discriminated;
                    } else {
                        for (Schema im : models) {
                            Example innerExample = fromProperty(property.getType(), im, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                            if (innerExample != null) {
                                output = innerExample;
                                break;
                            }
                        }
                        if (output == null) {
                            output = requiredByMemberExample(composedSchema, models, true, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                        }
                    }
                }
            }
        } else if ((scalarMember = scalarCompositionMember(property, definitions)) != null) {
            // an OpenAPI 3.1 allOf/oneOf/anyOf of scalar schemas, which swagger-parser types as an object
            if (example != null) {
                output = generateExampleForType(primaryType(scalarMember, definitions), property, example, chargeAuthorExample, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
            } else if (property.getDefault() != null) {
                output = enumMemberExample(enumMemberNode(property, property.getDefault()), budget);
            } else {
                // its own generator, so the realistic values drawn after this value are those drawn before it had one
                SampleDataGenerator memberGenerator = generator == null ? null : new SampleDataGenerator(Objects.hash(generationOptions.getSeed(), location.toString()));
                output = fromProperty(null, scalarMember, definitions, processedModels, modelsStartedProcessing, location, memberGenerator, generationOptions, direction);
            }
        } else if (output == null && property.getTypes() != null && !property.getTypes().isEmpty()) {
            // OpenAPI 3.1 type arrays (e.g. type: [string, "null"]) — pick the first non-null type
            String primaryType = resolveOas31PrimaryType(property.getTypes());
            if (primaryType != null) {
                output = generateExampleForType(primaryType, property, example, chargeAuthorExample, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
            }
        } else if (property.getClass() == Schema.class && property.getProperties() == null && firstNonNull(property.getEnum()) != null) {
            // an enum declared without a type is a plain Schema (any type the parser infers from the
            // values is not reliable), so the example is an enum member keeping that member's JSON type
            Object value = example != null ? example : property.getDefault() != null ? property.getDefault() : firstNonNull(property.getEnum());
            output = enumMemberExample(enumMemberNode(property, value), example == null || chargeAuthorExample ? budget : null);
        } else if (property.getClass() == Schema.class && property.getProperties() == null && isScalar(property.getType()) && example == null && property.getDefault() != null) {
            // the default of an OpenAPI 3.0 allOf of scalars, which swagger-parser merges into a plain Schema
            output = enumMemberExample(enumMemberNode(property, property.getDefault()), budget);
        } else if (property.getProperties() != null) {
            if (example != null) {
                try {
                    output = Json.mapper().readValue(authorExampleJson(example, chargeAuthorExample ? budget : null), ObjectExample.class);
                } catch (IOException e) {
                    if (MOCK_SERVER_LOGGER.isEnabledForInstance(Level.INFO)) {
                        MOCK_SERVER_LOGGER.logEvent(
                            new LogEntry()
                                .setMessageFormat("unable to convert{}to JsonNode")
                                .setArguments(example)
                        );
                    }
                    output = new ObjectExample();
                }
            } else {
                ObjectExample ex = new ObjectExample();

                if (property.getProperties() != null) {
                    Map<String, Schema> properties = property.getProperties();
                    for (String propertyKey : ExampleConstraints.propertyNames(property, properties, direction)) {
                        Schema inner = properties.get(propertyKey);
                        if (omittedFromExample(inner, direction)) {
                            continue;
                        }
                        budget.countCharacters(propertyKey.length());
                        Example propExample = fromProperty(propertyKey, inner, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                        ex.put(propertyKey, propExample);
                    }
                }

                output = ex;
            }

        }
        if (property.getAdditionalProperties() instanceof Schema<?> inner) {
            if (inner != null) {
                // emit at least minProperties entries (default 3) so a minProperties constraint on a
                // free-form / additionalProperties object is satisfied; clamp to a small cap.
                int additionalCount = 3;
                Integer minProperties = property.getMinProperties();
                int alreadyPresent = output instanceof ObjectExample existing ? existing.keySet().size() : 0;
                if (minProperties != null) {
                    int needed = minProperties - alreadyPresent;
                    if (needed > additionalCount) {
                        additionalCount = Math.min(needed, PROPERTY_CAP);
                    }
                }
                Integer maxProperties = property.getMaxProperties();
                if (maxProperties != null && alreadyPresent + additionalCount > maxProperties) {
                    additionalCount = Math.max(maxProperties - alreadyPresent, 0);
                    if (output == null) {
                        output = new ObjectExample();
                    }
                }
                for (int i = 1; i <= additionalCount; i++) {
                    Example innerExample = fromProperty(inner.getType(), inner, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                    if (innerExample != null) {
                        if (output == null) {
                            output = new ObjectExample();
                        }
                        ObjectExample on = null;
                        if (output instanceof ObjectExample objectExample) {
                            on = objectExample;
                        }
                        String key = "additionalProp" + i;
                        if (innerExample.getName() == null) {
                            innerExample.setName(key);
                        }

                        if (on != null && !on.keySet().contains(key)) {
                            budget.countCharacters(key.length());
                            on.put(key, innerExample);
                        }
                    }
                }
            }
        } else if (property.getAdditionalProperties() instanceof Boolean && output == null) {
            output = new ObjectExample();
        }
        // after additionalProperties, so the values drawn for them still are; a const is a one-member enum
        Example generated = output;
        if (constValue instanceof JsonNode node && node.isNull()) {
            budget.release(budget.getNodes() - generatedNodesBefore, budget.getCharacters() - generatedCharactersBefore);
            output = allowsNull(property) ? new NullExample() : null;
        } else if (constValue != null) {
            output = typedEnumExample(property, Collections.singletonList(constValue), null, output, budget, generatedNodesBefore, generatedCharactersBefore);
        } else if (enumValue) {
            output = typedEnumExample(property, enumMembers, property.getDefault(), output, budget, generatedNodesBefore, generatedCharactersBefore);
        }
        if (output instanceof ArrayExample arrayExample && property.getItems() != null) {
            nameNullItems(arrayExample, property.getItems());
        }
        if (output != null) {
            if (attribute != null) {
                output.setAttribute(attribute);
            }
            if (wrapped) {
                if (name != null) {
                    output.setWrappedName(name);
                }
            } else if (name != null) {
                output.setName(name);
            }
            output.setNamespace(namespace);
            output.setPrefix(prefix);
            output.setWrapped(wrapped);
        }
        // a $ref or composed schema passes through a value already charged where it was generated
        if (property.get$ref() == null && (!(property instanceof ComposedSchema) || output != generated) && (example == null || chargeAuthorExample)) {
            countStringCharacters(output, budget);
        }
        return output;
    }

    private static int lengthOf(String value) {
        return value != null ? value.length() : 0;
    }

    private static void countStringCharacters(Example example, GenerationBudget budget) {
        if (example instanceof StringExample stringExample && stringExample.getValue() != null) {
            budget.countCharacters(stringExample.getValue().length());
        }
    }

    /**
     * @return the JSON of an author-declared object or array example, charged before it is parsed to
     * {@code budget}, when that is not {@code null} (a repeat use of the schema)
     */
    private static String authorExampleJson(Object example, GenerationBudget budget) {
        String json = example.toString();
        if (budget != null) {
            budget.countCharacters(json.length());
        }
        return json;
    }

    public static Example alreadyProcessedRefExample(String name, Map<String, Schema> definitions, Map<String, Example> processedModels) {
        if (processedModels.get(name) != null) {
            return processedModels.get(name);
        }
        Schema<?> model = definitions.get(name);
        if (model == null) {
            return null;
        }
        Example output = null;

        // look at type — check both getType() (OAS 3.0) and getTypes() (OAS 3.1)
        String resolvedType = model.getType();
        if (resolvedType == null) {
            resolvedType = resolveOas31PrimaryType(model.getTypes());
        }
        if (resolvedType != null) {
            if ("object".equals(resolvedType)) {
                return new ObjectExample();
            } else if ("string".equals(resolvedType)) {
                return new StringExample("");
            } else if ("integer".equals(resolvedType)) {
                return new IntegerExample(0);
            } else if ("long".equals(resolvedType)) {
                return new LongExample(0);
            } else if ("float".equals(resolvedType)) {
                return new FloatExample(0);
            } else if ("double".equals(resolvedType)) {
                return new DoubleExample(0);
            }
        }

        return output;
    }


    public static void mergeTo(ObjectExample output, List<Example> examples) {
        for (Example ex : examples) {
            if (ex instanceof ObjectExample objectExample) {
                Map<String, Example> values = objectExample.getValues();
                if (values != null) {
                    output.putAll(values);
                }
            }
        }
    }

    /**
     * Undoes the swagger-parser {@code resolveFully}/{@code resolveCombinators} artefact whereby a
     * scalar schema flattened from {@code allOf: [ $ref to a scalar ]} ends up with its {@code example}
     * wrapped in a single-element {@link Collection} (a {@code Set} or {@code List}). For a scalar-typed
     * schema such a collection is never a valid example, so it is unwrapped to the contained value.
     * Non-scalar schemas (objects, arrays) and multi-element collections are returned unchanged. See #2357.
     */
    public static Object normalizeFlattenedExample(Object example, Schema<?> schema) {
        if (example instanceof Collection<?> collection && collection.size() == 1 && isScalarType(schema)) {
            return collection.iterator().next();
        }
        return example;
    }

    private static boolean isScalarType(Schema<?> schema) {
        if (schema == null) {
            return false;
        }
        String type = schema.getType();
        if (type == null) {
            type = resolveOas31PrimaryType(schema.getTypes());
        }
        return "string".equals(type) || "integer".equals(type) || "number".equals(type) || "boolean".equals(type);
    }

    /** @return whether the schema is the OpenAPI 3.1 boolean schema {@code false} */
    private static boolean isFalseSchema(Schema<?> schema) {
        return schema != null && Boolean.FALSE.equals(schema.getBooleanSchemaValue());
    }

    private static boolean requiresAFalseProperty(Schema<?> schema) {
        if (schema.getRequired() == null || schema.getProperties() == null) {
            return false;
        }
        // required only applies to an object, so a schema typed as something else can still have a value
        if (schema.getTypes() != null ? !schema.getTypes().contains("object") : schema.getType() != null && !"object".equals(schema.getType())) {
            return false;
        }
        for (String required : schema.getRequired()) {
            if (isFalseSchema(schema.getProperties().get(required))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a property must be omitted from the example: an OpenAPI 3.1 {@code false} schema allows no value, and
     * given the generation {@link Direction}, {@code readOnly} properties are excluded from {@link Direction#REQUEST}
     * examples and {@code writeOnly} properties from {@link Direction#RESPONSE} examples (per the OpenAPI spec).
     * {@link Direction#UNSPECIFIED} (and a {@code null} direction) never excludes by direction, preserving the
     * historic behaviour where direction is unknown.
     */
    static boolean omittedFromExample(Schema<?> propertySchema, Direction direction) {
        if (isFalseSchema(propertySchema)) {
            return true;
        }
        if (propertySchema == null || direction == null || direction == Direction.UNSPECIFIED) {
            return false;
        }
        if (direction == Direction.REQUEST) {
            return Boolean.TRUE.equals(propertySchema.getReadOnly());
        }
        return Boolean.TRUE.equals(propertySchema.getWriteOnly());
    }

    /**
     * The example of an object whose {@code oneOf}/{@code anyOf} members only name the properties it
     * requires, such as {@code oneOf: [{required: [a]}, {required: [b]}]}: the own properties that the
     * object or the first usable member requires and the direction keeps. A member is usable when every
     * property it requires is an own property the direction keeps, each of those own properties
     * generates an example and, for a {@code oneOf}, they do not include all the properties another
     * member requires. A {@code oneOf} with any member that is not required-only is left alone, since that member
     * could match the example too. Returns {@code null} when no member is usable.
     */
    private static Example requiredByMemberExample(ComposedSchema composedSchema, List<Schema> members, boolean exclusive, Map<String, Schema> definitions, Map<String, Example> processedModels, Set<String> modelsStartedProcessing, StringBuilder location, SampleDataGenerator generator, GenerationOptions generationOptions, Direction direction) {
        Map<String, Schema> ownProperties = composedSchema.getProperties();
        if (ownProperties == null || ownProperties.isEmpty()) {
            return null;
        }
        if (exclusive && !members.stream().filter(Objects::nonNull).allMatch(ExampleBuilder::isRequiredOnly)) {
            return null;
        }
        for (Schema<?> member : members) {
            if (!isRequiredOnly(member)) {
                continue;
            }
            Set<String> names = new LinkedHashSet<>();
            for (Map.Entry<String, Schema> entry : ownProperties.entrySet()) {
                boolean required = member.getRequired().contains(entry.getKey()) || (composedSchema.getRequired() != null && composedSchema.getRequired().contains(entry.getKey()));
                if (required && !omittedFromExample(entry.getValue(), direction)) {
                    names.add(entry.getKey());
                }
            }
            if (!names.containsAll(member.getRequired()) || (exclusive && satisfiesAnotherMember(names, member, members))) {
                continue;
            }
            ObjectExample example = new ObjectExample();
            for (String name : names) {
                generationOptions.getBudget().countCharacters(name.length());
                Example propertyExample = fromProperty(name, ownProperties.get(name), definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                if (propertyExample == null) {
                    // without a required property the example would match no member, so try the next one
                    example = null;
                    break;
                }
                example.put(name, propertyExample);
            }
            if (example != null) {
                return example;
            }
        }
        return null;
    }

    private static boolean satisfiesAnotherMember(Set<String> names, Schema<?> chosen, List<Schema> members) {
        for (Schema<?> other : members) {
            if (other != chosen && isRequiredOnly(other) && names.containsAll(other.getRequired())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the member only lists {@code required}, besides annotations such as {@code description}: any
     * other keyword could reject the example or make it match another member.
     */
    private static boolean isRequiredOnly(Schema<?> member) {
        return member != null
            && member.getRequired() != null && !member.getRequired().isEmpty()
            && !(member instanceof ComposedSchema)
            && member.get$ref() == null && member.getType() == null && (member.getTypes() == null || member.getTypes().isEmpty())
            && member.getProperties() == null && member.getPatternProperties() == null && member.getAdditionalProperties() == null
            && member.getPropertyNames() == null && member.getUnevaluatedProperties() == null
            && member.getMinProperties() == null && member.getMaxProperties() == null
            && member.getDependentRequired() == null && member.getDependentSchemas() == null
            && member.getItems() == null && member.getPrefixItems() == null && member.getContains() == null
            && member.getMinItems() == null && member.getMaxItems() == null && member.getUniqueItems() == null
            && member.getEnum() == null && member.getConst() == null && member.getNot() == null
            && member.getAllOf() == null && member.getOneOf() == null && member.getAnyOf() == null
            && member.getIf() == null && member.getThen() == null && member.getElse() == null
            && member.getFormat() == null && member.getPattern() == null && member.getMinLength() == null && member.getMaxLength() == null
            && member.getMinimum() == null && member.getMaximum() == null && member.getMultipleOf() == null
            && member.getExclusiveMinimum() == null && member.getExclusiveMaximum() == null
            && member.getExclusiveMinimumValue() == null && member.getExclusiveMaximumValue() == null
            && member.getNullable() == null && member.getDiscriminator() == null;
    }

    /**
     * Builds an example for a {@code oneOf}/{@code anyOf} schema that declares a {@code discriminator}:
     * a concrete subschema is selected and the discriminator property is set to the matching value.
     * When an explicit {@code mapping} is present its first entry is used ({@code value -> schema ref});
     * otherwise the first subschema is used and, if it is a {@code $ref}, the referenced schema's short
     * name is the discriminator value. Returns {@code null} when the schema declares no usable
     * discriminator, so the caller falls back to its default first-non-null selection.
     */
    @SuppressWarnings("unchecked")
    private static Example discriminatedExample(ComposedSchema composedSchema, List<Schema> members, Map<String, Schema> definitions, Map<String, Example> processedModels, Set<String> modelsStartedProcessing, StringBuilder location, SampleDataGenerator generator, GenerationOptions generationOptions, Direction direction) {
        Discriminator discriminator = composedSchema.getDiscriminator();
        if (discriminator == null || discriminator.getPropertyName() == null || members == null || members.isEmpty()) {
            return null;
        }
        String propertyName = discriminator.getPropertyName();
        Map<String, String> mapping = discriminator.getMapping();
        Schema<?> chosenSchema;
        String discriminatorValue;
        if (mapping != null && !mapping.isEmpty()) {
            Map.Entry<String, String> first = mapping.entrySet().iterator().next();
            discriminatorValue = first.getKey();
            // the mapping value may be a bare schema name or a full $ref; fromProperty resolves both by
            // taking the segment after the last '/', so a bare name looks up directly in definitions
            Schema<Object> ref = new Schema<>();
            ref.set$ref(first.getValue());
            chosenSchema = ref;
        } else {
            chosenSchema = members.get(0);
            discriminatorValue = refShortName(chosenSchema.get$ref());
        }
        Example inner = fromProperty(null, chosenSchema, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
        if (inner instanceof ObjectExample objectExample && discriminatorValue != null) {
            generationOptions.getBudget().countCharacters(propertyName.length() + discriminatorValue.length());
            objectExample.put(propertyName, new StringExample(discriminatorValue));
        }
        return inner;
    }

    private static String refShortName(String ref) {
        if (ref == null) {
            return null;
        }
        return ref.substring(ref.lastIndexOf('/') + 1);
    }

    /**
     * Effective inclusive minimum for numeric generation, folding in {@code exclusiveMinimum}.
     * Supports both OpenAPI 3.0 ({@code exclusiveMinimum} boolean flag paired with {@code minimum})
     * and OpenAPI 3.1 ({@code exclusiveMinimumValue} numeric). Returns a value strictly greater than
     * the exclusive bound by {@code step}; {@code null} when no minimum constraint applies.
     */
    static BigDecimal effectiveMinimum(Schema<?> property, BigDecimal step) {
        BigDecimal exclusiveValue = property.getExclusiveMinimumValue();
        if (exclusiveValue != null) {
            return exclusiveValue.add(step);
        }
        BigDecimal minimum = property.getMinimum();
        if (minimum != null && Boolean.TRUE.equals(property.getExclusiveMinimum())) {
            return minimum.add(step);
        }
        return minimum;
    }

    /**
     * Effective inclusive maximum for numeric generation, folding in {@code exclusiveMaximum}
     * (both the OpenAPI 3.0 boolean-flag and 3.1 numeric forms). Returns a value strictly less than
     * the exclusive bound by {@code step}; {@code null} when no maximum constraint applies.
     */
    static BigDecimal effectiveMaximum(Schema<?> property, BigDecimal step) {
        BigDecimal exclusiveValue = property.getExclusiveMaximumValue();
        if (exclusiveValue != null) {
            return exclusiveValue.subtract(step);
        }
        BigDecimal maximum = property.getMaximum();
        if (maximum != null && Boolean.TRUE.equals(property.getExclusiveMaximum())) {
            return maximum.subtract(step);
        }
        return maximum;
    }

    private static final BigDecimal INTEGER_STEP = BigDecimal.ONE;
    private static final BigDecimal DECIMAL_STEP = new BigDecimal("0.01");

    /**
     * Number of array items to emit for the given items schema, honouring {@code minItems} /
     * {@code maxItems}. Defaults to 1 when unconstrained (historic behaviour) and never emits more than
     * {@code maxItems} (treating {@code maxItems < 1} as 0). Each item is at least one value of the
     * budget, so a {@code minItems} above the values left throws before any item is generated.
     */
    static int arrayItemCount(Schema<?> arraySchema, GenerationBudget budget) {
        int count = 1;
        Integer minItems = arraySchema.getMinItems();
        if (minItems != null && minItems > 1) {
            count = minItems;
        }
        Integer maxItems = arraySchema.getMaxItems();
        if (maxItems != null && maxItems < count) {
            count = Math.max(maxItems, 0);
        }
        budget.checkNodesFit(count);
        return count;
    }

    // free-form minProperties cap — larger than the array cap because object property counts
    // requested via minProperties tend to be modest but more than a handful.
    private static final int PROPERTY_CAP = 10;

    /**
     * Static-mode integer sample that respects effective (exclusive-folded) bounds: returns the
     * {@code fallback} sample when it lies within the bounds, otherwise the nearest in-bounds value.
     * Keeps the historic sample (0) for unconstrained schemas while ensuring a constrained value
     * (e.g. {@code exclusiveMinimum: 0}) is not violated even when realistic generation is off.
     */
    private static int intSampleWithin(BigDecimal minimum, BigDecimal maximum, int fallback) {
        // clamp the BigDecimal bounds to the int range first so a bound beyond Integer.MAX/MIN_VALUE
        // (e.g. a malformed int32 schema with exclusiveMinimum: 3000000000) is not silently truncated
        // by BigDecimal.intValue()'s modular conversion.
        int value = fallback;
        if (minimum != null) {
            int min = clampToInt(minimum);
            if (value < min) {
                value = min;
            }
        }
        if (maximum != null) {
            int max = clampToInt(maximum);
            if (value > max) {
                value = max;
            }
        }
        return value;
    }

    private static int clampToInt(BigDecimal value) {
        if (value.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
            return Integer.MAX_VALUE;
        }
        if (value.compareTo(BigDecimal.valueOf(Integer.MIN_VALUE)) < 0) {
            return Integer.MIN_VALUE;
        }
        return value.intValue();
    }

    /**
     * Static-mode long sample that respects effective (exclusive-folded) bounds — like
     * {@link #intSampleWithin(BigDecimal, BigDecimal, int)} but using {@code long} arithmetic so int64
     * bounds beyond the int range (e.g. {@code exclusiveMinimum: 3000000000}) are not truncated.
     */
    private static long longSampleWithin(BigDecimal minimum, BigDecimal maximum, long fallback) {
        // clamp to the long range first (mirrors intSampleWithin/clampToInt) so a bound beyond
        // Long.MAX/MIN_VALUE is not silently truncated by BigDecimal.longValue()'s modular conversion.
        long value = fallback;
        if (minimum != null) {
            long min = clampToLong(minimum);
            if (value < min) {
                value = min;
            }
        }
        if (maximum != null) {
            long max = clampToLong(maximum);
            if (value > max) {
                value = max;
            }
        }
        return value;
    }

    private static long clampToLong(BigDecimal value) {
        if (value.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0) {
            return Long.MAX_VALUE;
        }
        if (value.compareTo(BigDecimal.valueOf(Long.MIN_VALUE)) < 0) {
            return Long.MIN_VALUE;
        }
        return value.longValue();
    }

    /**
     * Static-mode decimal sample that respects effective (exclusive-folded) bounds — analogous to
     * {@link #intSampleWithin(BigDecimal, BigDecimal, int)} for number schemas.
     */
    private static BigDecimal decimalSampleWithin(BigDecimal minimum, BigDecimal maximum, BigDecimal fallback) {
        BigDecimal value = fallback;
        if (minimum != null && value.compareTo(minimum) < 0) {
            value = minimum;
        }
        if (maximum != null && value.compareTo(maximum) > 0) {
            value = maximum;
        }
        return value;
    }

    private static int intMultipleOf(Schema<?> property, int value, BigDecimal minimum, BigDecimal maximum) {
        return property.getMultipleOf() == null ? value : clampToInt(ExampleConstraints.multipleOfWithin(BigDecimal.valueOf(value), property.getMultipleOf(), minimum, maximum, true));
    }

    private static long longMultipleOf(Schema<?> property, long value, BigDecimal minimum, BigDecimal maximum) {
        return property.getMultipleOf() == null ? value : clampToLong(ExampleConstraints.multipleOfWithin(BigDecimal.valueOf(value), property.getMultipleOf(), minimum, maximum, true));
    }

    private static double doubleMultipleOf(Schema<?> property, double value, BigDecimal minimum, BigDecimal maximum) {
        return property.getMultipleOf() == null ? value : ExampleConstraints.multipleOfWithin(BigDecimal.valueOf(value), property.getMultipleOf(), minimum, maximum, false).doubleValue();
    }

    private static float floatMultipleOf(Schema<?> property, float value, BigDecimal minimum, BigDecimal maximum) {
        return property.getMultipleOf() == null ? value : ExampleConstraints.multipleOfWithin(new BigDecimal(Float.toString(value)), property.getMultipleOf(), minimum, maximum, false).floatValue();
    }

    private static BigDecimal decimalMultipleOf(Schema<?> property, BigDecimal value, BigDecimal minimum, BigDecimal maximum) {
        return property.getMultipleOf() == null ? value : ExampleConstraints.multipleOfWithin(value, property.getMultipleOf(), minimum, maximum, false);
    }

    /**
     * Generates a {@link StringExample} that satisfies a {@code pattern} (regex) or {@code time}
     * format constraint, or {@code null} when neither applies or the constraint cannot be honoured
     * (the caller then keeps its existing default behaviour). When the realistic-values flag is off the
     * run's own seeded generator is used, so pattern/time fields still produce valid, repeatable example data.
     * <p>
     * A {@code pattern} takes priority over a recognised string {@code format} (uri/hostname/ipv4/ipv6):
     * a pattern is the more specific constraint and a format-shaped value may not satisfy it. When the value
     * made from the pattern is not a valid format, {@code formatValue} (else the format's placeholder) is used
     * where it matches the pattern, see {@link ExampleConstraints#reconcilePatternAndFormat}.
     */
    private static StringExample constrainedStringExample(Schema<?> property, SampleDataGenerator generator, GenerationOptions generationOptions, String formatValue) {
        String pattern = property.getPattern();
        boolean time = "time".equals(property.getFormat());
        if (!isNotBlank(pattern) && !time) {
            return null;
        }
        SampleDataGenerator effectiveGenerator = generator != null ? generator : generationOptions.placeholderPatternGenerator();
        if (isNotBlank(pattern)) {
            String generated = effectiveGenerator.regexify(pattern, generationOptions.getBudget().remainingCharacters());
            if (generated != null) {
                String format = property.getFormat();
                String reconciled = ExampleConstraints.reconcilePatternAndFormat(pattern, format, generated, formatValue != null ? formatValue : ExampleConstraints.formatSample(format), generationOptions.getBudget().patternReads());
                return new StringExample(fitKeepingPattern(reconciled, property, generationOptions.getBudget()));
            }
        }
        if (time) {
            return new StringExample(effectiveGenerator.timeString());
        }
        return null;
    }

    /**
     * @return {@code value}, the value a typed format schema (email, uuid, date, date-time) generated, unless
     * the schema also has a {@code pattern} it does not match, when the pattern is honoured as in
     * {@link #constrainedStringExample}; then fitted to {@code minLength} and {@code maxLength}
     */
    private static String constrainedFormatValue(Schema<?> property, String value, SampleDataGenerator generator, GenerationOptions generationOptions) {
        String constrained = value;
        if (isNotBlank(property.getPattern()) && Boolean.FALSE.equals(ExampleConstraints.matchesPattern(property.getPattern(), value, generationOptions.getBudget().patternReads()))) {
            StringExample fromPattern = constrainedStringExample(property, generator, generationOptions, value);
            if (fromPattern != null) {
                constrained = fromPattern.getValue();
            }
        }
        return fitKeepingPattern(constrained, property, generationOptions.getBudget());
    }

    private static BoundedPattern.Reads patternReads(GenerationOptions generationOptions) {
        return generationOptions != null && generationOptions.getBudget() != null ? generationOptions.getBudget().patternReads() : BoundedPattern.Reads.forRun();
    }

    /**
     * @return {@code value} fitted to the schema's {@code minLength} and {@code maxLength}; when the padded or
     * cut value no longer matches its {@code pattern}, the more explicit constraint, or that cannot be checked
     * within the run's pattern budget, a value of an allowed length made from the pattern by
     * {@link PatternLengthFit}, keeping the fitted value's characters where the pattern allows, else {@code value}
     */
    private static String fitKeepingPattern(String value, Schema<?> property, GenerationBudget budget) {
        String fitted = ExampleConstraints.fitLength(value, property.getFormat(), property.getMinLength(), property.getMaxLength(), budget);
        if (fitted.equals(value) || !isNotBlank(property.getPattern()) || Boolean.TRUE.equals(ExampleConstraints.matchesPattern(property.getPattern(), fitted, budget.patternReads()))) {
            return fitted;
        }
        String fromPattern = PatternLengthFit.fit(property.getPattern(), value, fitted, property.getFormat(), property.getMinLength(), property.getMaxLength(), budget.remainingCharacters(), budget.patternReads());
        return fromPattern != null ? fromPattern : value;
    }

    /**
     * Resolves the primary (non-null) type from an OpenAPI 3.1 type array.
     * For example, {@code type: [string, "null"]} returns {@code "string"}.
     * If all types are "null", returns null.
     */
    static String resolveOas31PrimaryType(Set<String> types) {
        if (types == null || types.isEmpty()) {
            return null;
        }
        for (String type : types) {
            if (!"null".equals(type)) {
                return type;
            }
        }
        return null;
    }

    /**
     * Converts a per-field override value (from {@link GenerationOptions}) into the matching
     * {@link Example} type so it serialises with the right JSON shape (string vs number vs boolean).
     * Unknown/complex types fall back to their {@code toString()} as a string example.
     */
    private static Example overrideToExample(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean booleanValue) {
            return new BooleanExample(booleanValue);
        }
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return new IntegerExample(((Number) value).intValue());
        }
        if (value instanceof Long longValue) {
            return new LongExample(longValue);
        }
        if (value instanceof BigDecimal bigDecimal) {
            return new DecimalExample(bigDecimal);
        }
        if (value instanceof Number number) {
            return new DoubleExample(number.doubleValue());
        }
        return new StringExample(value.toString());
    }

    private static BigDecimal toBigDecimal(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        try {
            return value != null ? new BigDecimal(value.toString()) : null;
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    private static <T> T firstNonNull(List<T> values) {
        if (values != null) {
            for (T value : values) {
                if (value != null) {
                    return value;
                }
            }
        }
        return null;
    }

    /**
     * Gives the example of a schema with an {@code enum} or {@code const} (and no author example) a
     * value it allows: {@code generated} when it is a member or {@code defaultValue}, otherwise the
     * default or the first non-null member. Members that are all {@code null}, with no default, give
     * no example. {@code generated} is still built first so realistic values drawn after it do not move,
     * and what was counted for it since {@code nodesBefore}/{@code charactersBefore} is released when it is discarded.
     */
    private static Example typedEnumExample(Schema<?> property, List<?> members, Object defaultValue, Example generated, GenerationBudget budget, long nodesBefore, long charactersBefore) {
        Object chosen = defaultValue != null ? defaultValue : firstNonNull(members);
        JsonNode generatedNode = chosen != null && generated != null ? exampleNode(generated) : null;
        if (generatedNode != null) {
            if (sameJsonValue(generatedNode, enumMemberNode(property, defaultValue))) {
                return generated;
            }
            for (Object member : members) {
                if (sameJsonValue(generatedNode, enumMemberNode(property, member))) {
                    return generated;
                }
            }
        }
        budget.release(budget.getNodes() - nodesBefore, budget.getCharacters() - charactersBefore);
        return chosen != null ? enumMemberExample(enumMemberNode(property, chosen), budget) : null;
    }

    /**
     * @return the schema's OpenAPI 3.1 {@code const}, or the {@link #CONST_EXTENSION} value, with a
     * {@code null} const as a JSON null node; {@code null} when the schema has no const
     */
    private static Object constValue(Schema<?> property) {
        if (property.getConst() != null) {
            return property.getConst();
        }
        Map<String, Object> extensions = property.getExtensions();
        if (extensions != null && extensions.containsKey(CONST_EXTENSION)) {
            Object value = extensions.get(CONST_EXTENSION);
            return value != null ? value : JsonNodeFactory.instance.nullNode();
        }
        return null;
    }

    /**
     * @return the members an example of the schema must be one of: its {@link #ENUM_EXTENSION} members when
     * it has them, otherwise its {@code enum}
     */
    public static List<?> enumMembers(Schema<?> schema) {
        Map<String, Object> extensions = schema.getExtensions();
        return extensions != null && extensions.get(ENUM_EXTENSION) instanceof List<?> members ? members : schema.getEnum();
    }

    private static boolean allowsNull(Schema<?> schema) {
        if (Boolean.TRUE.equals(schema.getNullable())) {
            return true;
        }
        Set<String> types = schema.getTypes() != null && !schema.getTypes().isEmpty() ? schema.getTypes() : schema.getType() != null ? Set.of(schema.getType()) : Set.of();
        // swagger-parser gives a property declared without a type the type object
        return types.isEmpty() || types.contains("null") || types.equals(Set.of("object"));
    }

    /**
     * @return the member to generate an OpenAPI 3.1 schema's value from, when the schema is an
     * {@code allOf}, {@code oneOf} or {@code anyOf} whose members are all scalar (or {@code null}, or
     * annotation only) and it declares no type but object and no structure of its own; otherwise {@code null}
     */
    private static Schema<?> scalarCompositionMember(Schema<?> property, Map<String, Schema> definitions) {
        List<Schema> members = property.getAllOf() != null ? property.getAllOf() : property.getOneOf() != null ? property.getOneOf() : property.getAnyOf();
        if (members == null || members.isEmpty() || property.getProperties() != null || property.getItems() != null
            || property.getAdditionalProperties() != null || property.getDiscriminator() != null
            || (property.getTypes() != null && !property.getTypes().isEmpty() && !property.getTypes().equals(Set.of("object")))) {
            return null;
        }
        Schema<?> chosen = null;
        for (Schema member : members) {
            Schema<?> resolved = referencedSchema(member, definitions);
            if (resolved == null) {
                return null;
            }
            String type = primaryType(resolved, definitions);
            if (isScalar(type)) {
                chosen = chosen != null ? chosen : member;
            } else if (type != null || resolved.getProperties() != null || resolved.getItems() != null || resolved.getAllOf() != null || resolved.getOneOf() != null || resolved.getAnyOf() != null) {
                return null;
            }
        }
        return chosen;
    }

    private static boolean isScalar(String type) {
        return "string".equals(type) || "integer".equals(type) || "number".equals(type) || "boolean".equals(type);
    }

    private static Schema<?> referencedSchema(Schema<?> schema, Map<String, Schema> definitions) {
        if (schema == null || schema.get$ref() == null) {
            return schema;
        }
        return definitions != null ? definitions.get(refShortName(schema.get$ref())) : null;
    }

    private static String primaryType(Schema<?> schema, Map<String, Schema> definitions) {
        Schema<?> resolved = referencedSchema(schema, definitions);
        if (resolved == null) {
            return null;
        }
        return resolved.getType() != null ? resolved.getType() : resolveOas31PrimaryType(resolved.getTypes());
    }

    /**
     * Gives the {@code null} items of an array example, such as those of an items {@code const: null}, the
     * type name a generated item of the items schema has, which XML uses as the element name of an unnamed item
     */
    private static void nameNullItems(ArrayExample arrayExample, Schema<?> items) {
        String type = items.getType() != null ? items.getType() : resolveOas31PrimaryType(items.getTypes());
        if (type == null) {
            return;
        }
        String typeName = switch (type) {
            case "integer" -> "int64".equals(items.getFormat()) ? "long" : "integer";
            case "number" -> "double".equals(items.getFormat()) ? "double" : "float".equals(items.getFormat()) ? "float" : "decimal";
            default -> type;
        };
        for (Example item : arrayExample.getItems()) {
            if (item instanceof NullExample nullExample) {
                nullExample.setTypeName(typeName);
            }
        }
    }

    /**
     * @return the JSON value of an enum member or default of {@code schema} as written, from the form
     * a typed OpenAPI 3.0 schema holds it in: a date as a {@link Date}, a date-time as an
     * {@link OffsetDateTime}, a {@code format: byte} string as the bytes its base64 decodes to and a
     * {@code format: binary} string as the bytes of its text; {@code null} for {@code null}
     */
    public static JsonNode enumMemberNode(Schema<?> schema, Object member) {
        if (member == null || member instanceof JsonNode) {
            return (JsonNode) member;
        } else if (member instanceof String text) {
            return JsonNodeFactory.instance.textNode(text);
        } else if (member instanceof Date date) {
            DateFormat format = new SimpleDateFormat("yyyy-MM-dd");
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            return JsonNodeFactory.instance.textNode(format.format(date));
        } else if (member instanceof OffsetDateTime dateTime) {
            return JsonNodeFactory.instance.textNode(dateTimeText(dateTime));
        } else if (member instanceof byte[] bytes) {
            // the parser base64-decodes a byte member; a binary member is converted with String.getBytes()
            return JsonNodeFactory.instance.textNode(schema instanceof ByteArraySchema ? Base64.getEncoder().encodeToString(bytes) : new String(bytes, Charset.defaultCharset()));
        } else if (member instanceof UUID uuid) {
            return JsonNodeFactory.instance.textNode(uuid.toString());
        }
        return Json.mapper().valueToTree(member);
    }

    /**
     * @return {@link OffsetDateTime#toString()} with the seconds always present, as RFC 3339 requires;
     * {@code toString()} drops them when they and the fraction are zero
     */
    private static String dateTimeText(OffsetDateTime dateTime) {
        String time = dateTime.toLocalTime().toString();
        return dateTime.toLocalDate() + "T" + (time.length() == 5 ? time + ":00" : time) + dateTime.getOffset().getId();
    }

    static JsonNode exampleNode(Example example) {
        JsonNodeFactory nodes = JsonNodeFactory.instance;
        if (example instanceof ObjectExample objectExample) {
            ObjectNode node = nodes.objectNode();
            for (String key : objectExample.keySet()) {
                JsonNode valueNode = objectExample.get(key) instanceof Example value ? exampleNode(value) : null;
                if (valueNode != null) {
                    node.set(key, valueNode);
                }
            }
            return node;
        } else if (example instanceof ArrayExample arrayExample) {
            ArrayNode node = nodes.arrayNode();
            for (Example item : arrayExample.getItems()) {
                JsonNode itemNode = exampleNode(item);
                if (itemNode != null) {
                    node.add(itemNode);
                }
            }
            return node;
        } else if (example instanceof StringExample stringExample) {
            return stringExample.getValue() != null ? nodes.textNode(stringExample.getValue()) : null;
        } else if (example instanceof BooleanExample booleanExample) {
            return nodes.booleanNode(booleanExample.getValue());
        } else if (example instanceof IntegerExample integerExample) {
            return nodes.numberNode(integerExample.getValue());
        } else if (example instanceof LongExample longExample) {
            return nodes.numberNode(longExample.getValue());
        } else if (example instanceof BigIntegerExample bigIntegerExample) {
            return nodes.numberNode(bigIntegerExample.getValue());
        } else if (example instanceof DecimalExample decimalExample) {
            return nodes.numberNode(decimalExample.getValue());
        } else if (example instanceof DoubleExample doubleExample) {
            return nodes.numberNode(doubleExample.getValue());
        } else if (example instanceof FloatExample floatExample) {
            return nodes.numberNode(floatExample.getValue());
        } else if (example instanceof NullExample) {
            return nodes.nullNode();
        }
        return null;
    }

    /**
     * Equality as JSON Schema's {@code enum} applies it: numbers are equal by value, so 1.0 equals 1,
     * and a float or double is compared as it is written, not by its binary value
     */
    private static boolean sameJsonValue(JsonNode generated, JsonNode member) {
        return member != null && generated.equals((left, right) -> {
            if (left.equals(right)) {
                return 0;
            }
            if (left.isNumber() && right.isNumber()) {
                BigDecimal leftValue = writtenDecimal(left);
                BigDecimal rightValue = writtenDecimal(right);
                return leftValue != null && rightValue != null && leftValue.compareTo(rightValue) == 0 ? 0 : 1;
            }
            return 1;
        }, member);
    }

    private static BigDecimal writtenDecimal(JsonNode number) {
        try {
            if (number.isFloat()) {
                return new BigDecimal(Float.toString(number.floatValue()));
            } else if (number.isDouble()) {
                return new BigDecimal(Double.toString(number.doubleValue()));
            }
            return number.decimalValue();
        } catch (NumberFormatException notFinite) {
            return null;
        }
    }

    /**
     * @param budget charged for the JSON of an object or array member when not {@code null}
     * @return an example with the member's own JSON type, or {@code null} for a JSON {@code null}
     */
    static Example enumMemberExample(JsonNode node, GenerationBudget budget) {
        if (node == null) {
            return null;
        }
        if (node.isObject() || node.isArray()) {
            try {
                String json = authorExampleJson(node, budget);
                return node.isObject() ? Json.mapper().readValue(json, ObjectExample.class) : Json.mapper().readValue(json, ArrayExample.class);
            } catch (IOException e) {
                return null;
            }
        } else if (node.isBoolean()) {
            return new BooleanExample(node.booleanValue());
        } else if (node.isIntegralNumber()) {
            if (node.canConvertToInt()) {
                return new IntegerExample(node.intValue());
            }
            return node.canConvertToLong() ? new LongExample(node.longValue()) : new BigIntegerExample(node.bigIntegerValue());
        } else if (node.isNumber()) {
            return new DecimalExample(node.decimalValue());
        } else if (node.isTextual()) {
            return new StringExample(node.textValue());
        }
        return null;
    }

    /**
     * Generates an example value for a schema based on its type string.
     * Used when the schema does not match any typed subclass (e.g. OpenAPI 3.1
     * schemas with {@code type} as an array).
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Example generateExampleForType(
        String type,
        Schema<?> property,
        Object example,
        boolean chargeAuthorExample,
        Map<String, Schema> definitions,
        Map<String, Example> processedModels,
        Set<String> modelsStartedProcessing,
        StringBuilder location,
        SampleDataGenerator generator,
        GenerationOptions generationOptions,
        Direction direction
    ) {
        GenerationBudget budget = generationOptions.getBudget();
        if (example == null && property.getEnum() != null && !property.getEnum().isEmpty()) {
            // the default or an enum member, never a generated value outside the enum (OpenAPI 3.1 also
            // infers a type for an enum declared without one); an enum of only null gives no example
            Object member = property.getDefault() != null ? property.getDefault() : firstNonNull(property.getEnum());
            return member != null ? enumMemberExample(enumMemberNode(property, member), budget) : null;
        }
        return switch (type) {
            case "string" -> {
                if (example != null) {
                    yield new StringExample(example.toString());
                }
                Object stringDefault = property.getDefault();
                if (stringDefault != null) {
                    yield new StringExample(stringDefault.toString());
                }
                // pattern (and the time format) take priority over a recognised format — but after an
                // explicit default/enum — matching the typed StringSchema branch's priority order
                StringExample patternOrTime = constrainedStringExample(property, generator, generationOptions, null);
                if (patternOrTime != null) {
                    yield patternOrTime;
                }
                String format = property.getFormat();
                String value;
                if ("date".equals(format)) {
                    value = generator != null ? generator.dateString() : SAMPLE_DATE_PROPERTY_VALUE;
                } else if ("date-time".equals(format)) {
                    value = generator != null ? generator.dateTimeString() : SAMPLE_DATETIME_PROPERTY_VALUE;
                } else if ("email".equals(format)) {
                    value = generator != null ? generator.email() : SAMPLE_EMAIL_PROPERTY_VALUE;
                } else if ("uuid".equals(format)) {
                    value = generator != null ? generator.uuid() : SAMPLE_UUID_PROPERTY_VALUE;
                } else if ("byte".equals(format)) {
                    value = generator != null ? generator.byteString() : SAMPLE_BYTE_PROPERTY_VALUE;
                } else if ("uri".equals(format)) {
                    value = generator != null ? generator.uri() : SAMPLE_URI_PROPERTY_VALUE;
                } else if ("url".equals(format)) {
                    value = generator != null ? generator.uri() : SAMPLE_STRING_PROPERTY_VALUE;
                } else if ("hostname".equals(format)) {
                    value = generator != null ? generator.hostname() : SAMPLE_HOSTNAME_PROPERTY_VALUE;
                } else if ("ipv4".equals(format)) {
                    value = generator != null ? generator.ipv4() : SAMPLE_IPV4_PROPERTY_VALUE;
                } else if ("ipv6".equals(format)) {
                    value = generator != null ? generator.ipv6() : SAMPLE_IPV6_PROPERTY_VALUE;
                } else if ("password".equals(format)) {
                    value = generator != null ? generator.password() : SAMPLE_STRING_PROPERTY_VALUE;
                } else {
                    // default/enum/pattern/time already handled above
                    value = generator != null ? generator.stringWithConstraints(property.getMinLength(), property.getMaxLength(), budget.remainingCharacters()) : SAMPLE_STRING_PROPERTY_VALUE;
                }
                yield new StringExample(ExampleConstraints.fitLength(value, format, property.getMinLength(), property.getMaxLength(), budget));
            }
            case "integer" -> {
                if (example != null) {
                    try {
                        if ("int64".equals(property.getFormat())) {
                            yield new LongExample(Long.parseLong(example.toString()));
                        }
                        // no/int32 format: an author example may exceed the int range (e.g. 3000000000) —
                        // fall back to Long, then BigInteger, so a valid author example is preserved rather
                        // than silently swallowed and replaced by a generated/sample value (mirrors the
                        // typed IntegerSchema branch)
                        try {
                            yield new IntegerExample(Integer.parseInt(example.toString()));
                        } catch (NumberFormatException tooLargeForInt) {
                            try {
                                yield new LongExample(Long.parseLong(example.toString()));
                            } catch (NumberFormatException tooLargeForLong) {
                                yield new BigIntegerExample(new BigInteger(example.toString()));
                            }
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
                BigDecimal intMin = effectiveMinimum(property, INTEGER_STEP);
                BigDecimal intMax = effectiveMaximum(property, INTEGER_STEP);
                if ("int64".equals(property.getFormat())) {
                    yield new LongExample(longMultipleOf(property, generator != null ? generator.longValue(intMin, intMax) : longSampleWithin(intMin, intMax, SAMPLE_LONG_PROPERTY_VALUE), intMin, intMax));
                }
                yield new IntegerExample(intMultipleOf(property, generator != null ? generator.integer(intMin, intMax) : intSampleWithin(intMin, intMax, SAMPLE_INT_PROPERTY_VALUE), intMin, intMax));
            }
            case "number" -> {
                if (example != null) {
                    try {
                        if ("float".equals(property.getFormat())) {
                            yield new FloatExample(Float.parseFloat(example.toString()));
                        } else if ("double".equals(property.getFormat())) {
                            yield new DoubleExample(Double.parseDouble(example.toString()));
                        }
                        yield new DecimalExample(new BigDecimal(example.toString()));
                    } catch (NumberFormatException ignored) {
                    }
                }
                BigDecimal numMin = effectiveMinimum(property, DECIMAL_STEP);
                BigDecimal numMax = effectiveMaximum(property, DECIMAL_STEP);
                if ("float".equals(property.getFormat())) {
                    yield new FloatExample(floatMultipleOf(property, generator != null ? generator.floatValue(numMin, numMax) : decimalSampleWithin(numMin, numMax, BigDecimal.valueOf(SAMPLE_FLOAT_PROPERTY_VALUE)).floatValue(), numMin, numMax));
                } else if ("double".equals(property.getFormat())) {
                    yield new DoubleExample(doubleMultipleOf(property, generator != null ? generator.doubleValue(numMin, numMax) : decimalSampleWithin(numMin, numMax, BigDecimal.valueOf(SAMPLE_DOUBLE_PROPERTY_VALUE)).doubleValue(), numMin, numMax));
                }
                yield new DecimalExample(decimalMultipleOf(property, generator != null ? generator.decimal(numMin, numMax) : decimalSampleWithin(numMin, numMax, new BigDecimal(SAMPLE_DECIMAL_PROPERTY_VALUE)), numMin, numMax));
            }
            case "boolean" -> {
                if (example != null) {
                    yield new BooleanExample(Boolean.parseBoolean(example.toString()));
                }
                Object defaultValue = property.getDefault();
                yield new BooleanExample(defaultValue instanceof Boolean b ? b : (generator != null ? generator.booleanValue() : SAMPLE_BOOLEAN_PROPERTY_VALUE));
            }
            case "object" -> {
                if (example != null) {
                    try {
                        // the 3.1 parser types a mixed oneOf as an object, so its example can be a scalar
                        Example authored = Json.mapper().readerFor(ObjectExample.class).readValue(authorExampleJson(example, chargeAuthorExample ? budget : null));
                        yield authored;
                    } catch (IOException e) {
                        if (MOCK_SERVER_LOGGER.isEnabledForInstance(Level.INFO)) {
                            MOCK_SERVER_LOGGER.logEvent(
                                new LogEntry()
                                    .setMessageFormat("unable to convert{}to JsonNode")
                                    .setArguments(example)
                            );
                        }
                        yield new ObjectExample();
                    }
                }
                ObjectExample objectEx = new ObjectExample();
                objectEx.setName(property.getName());
                if (property.getProperties() != null) {
                    Map<String, Schema> properties = (Map<String, Schema>) property.getProperties();
                    for (String propertyKey : ExampleConstraints.propertyNames(property, properties, direction)) {
                        if (omittedFromExample(properties.get(propertyKey), direction)) {
                            continue;
                        }
                        budget.countCharacters(propertyKey.length());
                        Example innerExample = fromProperty(propertyKey, properties.get(propertyKey), definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                        objectEx.put(propertyKey, innerExample);
                    }
                }
                yield objectEx;
            }
            case "array" -> {
                if (example != null) {
                    try {
                        yield Json.mapper().readValue(authorExampleJson(example, chargeAuthorExample ? budget : null), ArrayExample.class);
                    } catch (IOException e) {
                        if (MOCK_SERVER_LOGGER.isEnabledForInstance(Level.INFO)) {
                            MOCK_SERVER_LOGGER.logEvent(
                                new LogEntry()
                                    .setMessageFormat("unable to create example for{}because unable to convert{}to JsonNode")
                                    .setArguments(StringUtils.substringBeforeLast(location.toString(), "."))
                                    .setArguments(example)
                            );
                        }
                        yield new ArrayExample();
                    }
                }
                Schema<?> items = property.getItems();
                if (items != null) {
                    // emit minItems items (default 1 when unset); see the ArraySchema branch above.
                    int itemCount = arrayItemCount(property, budget);
                    ArrayExample arrayEx = new ArrayExample();
                    boolean built = itemCount == 0;
                    for (int i = 0; i < itemCount; i++) {
                        // null item name (not the array "type"): the array property name is the item element-name
                        // fallback in the XML serializer; see the ArraySchema branch above.
                        Example innerExample = fromProperty(null, items, definitions, processedModels, modelsStartedProcessing, location, generator, generationOptions, direction);
                        if (innerExample != null) {
                            arrayEx.add(innerExample);
                            built = true;
                        }
                    }
                    if (built) {
                        if (Boolean.TRUE.equals(property.getUniqueItems())) {
                            UniqueItems.makeUnique(arrayEx, referencedSchema(items, definitions), schema -> referencedSchema(schema, definitions), patternReads(generationOptions));
                        }
                        arrayEx.setName(property.getName());
                        yield arrayEx;
                    }
                }
                yield new ArrayExample();
            }
            default -> null;
        };
    }
}