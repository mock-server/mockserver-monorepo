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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import io.swagger.v3.oas.models.media.*;
import org.junit.Test;
import org.mockserver.openapi.examples.models.*;
import org.mockserver.testing.AllocationMeasurement;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertThrows;
import static org.hamcrest.Matchers.*;
import static org.mockserver.openapi.examples.ExampleBuilder.*;

/**
 * Deterministic (flag-off) coverage of {@link ExampleBuilder} default example generation.
 *
 * <p>Every test chooses realistic values per run through {@link GenerationOptions} (off, except the
 * few realistic cases), so it neither reads nor writes the JVM-wide {@code generateRealisticExampleValues}
 * and belongs in the parallel phase, even beside a class that sets it. The two-argument overload,
 * which reads that setting, is covered by {@link ExampleBuilderRealisticValuesTest}.
 *
 * <p>Locks in the correct default value for each primitive, format, container, composition and
 * OAS-3.1 form so regressions (e.g. a no-format {@code default}/{@code enum} being discarded, or
 * an integer-overflow author example being swallowed) are caught.
 */
public class ExampleBuilderTest {

    private static final Map<String, Schema> NO_DEFINITIONS = new HashMap<>();

    private static Example build(Schema<?> schema) {
        return fromSchema(schema, NO_DEFINITIONS, staticValues());
    }

    // realistic values explicitly off, so no test here reads the JVM-wide generateRealisticExampleValues
    private static GenerationOptions staticValues() {
        return new GenerationOptions(null, null, Boolean.FALSE);
    }

    // --- strings ---

    @Test
    public void shouldGenerateString() {
        assertThat(((StringExample) build(new StringSchema())).getValue(), is(SAMPLE_STRING_PROPERTY_VALUE));
    }

    @Test
    public void shouldGenerateDate() {
        assertThat(((StringExample) build(new DateSchema())).getValue(), is(SAMPLE_DATE_PROPERTY_VALUE));
    }

    @Test
    public void shouldGenerateDateTime() {
        assertThat(((StringExample) build(new DateTimeSchema())).getValue(), is(SAMPLE_DATETIME_PROPERTY_VALUE));
    }

    @Test
    public void shouldGenerateEmail() {
        assertThat(((StringExample) build(new EmailSchema())).getValue(), is(SAMPLE_EMAIL_PROPERTY_VALUE));
    }

    @Test
    public void shouldGenerateUuid() {
        assertThat(((StringExample) build(new UUIDSchema())).getValue(), is(SAMPLE_UUID_PROPERTY_VALUE));
    }

    @Test
    public void shouldGenerateByte() {
        assertThat(((StringExample) build(new ByteArraySchema())).getValue(), is(SAMPLE_BYTE_PROPERTY_VALUE));
    }

    @Test
    public void shouldGenerateUri() {
        StringSchema schema = new StringSchema();
        schema.setFormat("uri");
        // flag off: a fixed sample that is a valid uri, not the plain sample string
        assertThat(((StringExample) build(schema)).getValue(), is(SAMPLE_URI_PROPERTY_VALUE));
    }

    @Test
    public void shouldGenerateNetworkFormatsThatAreValidWithTheFlagOff() {
        StringSchema hostname = new StringSchema();
        hostname.setFormat("hostname");
        StringSchema ipv4 = new StringSchema();
        ipv4.setFormat("ipv4");
        StringSchema ipv6 = new StringSchema();
        ipv6.setFormat("ipv6");
        StringSchema url = new StringSchema();
        url.setFormat("url");
        assertThat(((StringExample) build(hostname)).getValue(), is(SAMPLE_HOSTNAME_PROPERTY_VALUE));
        assertThat(((StringExample) build(ipv4)).getValue(), is(SAMPLE_IPV4_PROPERTY_VALUE));
        assertThat(((StringExample) build(ipv6)).getValue(), is(SAMPLE_IPV6_PROPERTY_VALUE));
        // url is not a JSON Schema format, so it keeps the plain sample
        assertThat(((StringExample) build(url)).getValue(), is(SAMPLE_STRING_PROPERTY_VALUE));
    }

    @Test
    public void shouldFitTheSampleStringToItsLengthBounds() {
        StringSchema tooShort = new StringSchema();
        tooShort.setMinLength(20);
        StringSchema tooLong = new StringSchema();
        tooLong.setMaxLength(3);
        StringSchema within = new StringSchema();
        within.setMinLength(1);
        within.setMaxLength(100);
        assertThat(((StringExample) build(tooShort)).getValue(), is("some_string_valueaaa"));
        assertThat(((StringExample) build(tooLong)).getValue(), is("som"));
        assertThat(((StringExample) build(within)).getValue(), is(SAMPLE_STRING_PROPERTY_VALUE));
    }

    @Test
    public void shouldGeneratePassword() {
        assertThat(((StringExample) build(new PasswordSchema())).getValue(), is(SAMPLE_STRING_PROPERTY_VALUE));
    }

    @Test
    public void shouldUseStringDefault() {
        StringSchema schema = new StringSchema();
        schema.setDefault("the-default");
        assertThat(((StringExample) build(schema)).getValue(), is("the-default"));
    }

    @Test
    public void shouldUseStringEnum() {
        StringSchema schema = new StringSchema();
        schema.setEnum(List.of("first", "second"));
        assertThat(((StringExample) build(schema)).getValue(), is("first"));
    }

    // --- integers ---

    @Test
    public void shouldGenerateInt32() {
        IntegerSchema schema = new IntegerSchema();
        schema.setFormat("int32");
        assertThat(((IntegerExample) build(schema)).getValue(), is(SAMPLE_INT_PROPERTY_VALUE));
    }

    @Test
    public void shouldGenerateInt64() {
        IntegerSchema schema = new IntegerSchema();
        schema.setFormat("int64");
        assertThat(((LongExample) build(schema)).getValue(), is((long) SAMPLE_LONG_PROPERTY_VALUE));
    }

    @Test
    public void shouldGenerateNoFormatInteger() {
        // a plain integer (no format) with no default/enum yields the base-integer sample
        IntegerSchema schema = new IntegerSchema();
        schema.setFormat(null);
        assertThat(((IntegerExample) build(schema)).getValue(), is(SAMPLE_BASE_INTEGER_PROPERTY_VALUE));
    }

    @Test
    public void shouldUseNoFormatIntegerDefault() {
        // Fix 1: a no-format integer with a default must use the default, not 0
        IntegerSchema schema = new IntegerSchema();
        schema.setFormat(null);
        schema.setDefault(new BigDecimal(5));
        assertThat(((IntegerExample) build(schema)).getValue(), is(5));
    }

    @Test
    public void shouldUseNoFormatIntegerEnum() {
        // Fix 1: a no-format integer with an enum must use the first enum value, not 0
        IntegerSchema schema = new IntegerSchema();
        schema.setFormat(null);
        schema.setEnum(List.of(new BigDecimal(7), new BigDecimal(8)));
        assertThat(((IntegerExample) build(schema)).getValue(), is(7));
    }

    @Test
    public void shouldPreserveNoFormatIntegerOverflowExample() {
        // Fix 3: an author example too large for int must be preserved (via the Long fallback),
        // not swallowed by Integer.parseInt and replaced with a generated value.
        // (IntegerSchema retains a Long example; a value beyond long range is coerced to null by
        // the swagger model before it reaches ExampleBuilder, so Long is the meaningful boundary.)
        IntegerSchema schema = new IntegerSchema();
        schema.setFormat(null);
        schema.setExample(3000000000L);
        Example result = build(schema);
        assertThat(result, is(instanceOf(LongExample.class)));
        assertThat(((LongExample) result).getValue(), is(3000000000L));
    }

    @Test
    public void shouldPreserveNoFormatIntegerHugeOverflowExampleAsBigInteger() {
        // Fix 3: when an example string exceeds even the long range, the no-format integer branch
        // falls back to BigInteger rather than dropping the author example. A generic Schema is used
        // because IntegerSchema coerces an out-of-long-range example to null before ExampleBuilder runs.
        IntegerSchema integerSchema = new IntegerSchema() {
            @Override
            public Object getExample() {
                return new BigInteger("100000000000000000000");
            }
        };
        integerSchema.setFormat(null);
        Example result = build(integerSchema);
        assertThat(result, is(instanceOf(BigIntegerExample.class)));
        assertThat(((BigIntegerExample) result).getValue(), is(new BigInteger("100000000000000000000")));
    }

    // --- numbers ---

    @Test
    public void shouldGenerateFloat() {
        NumberSchema schema = new NumberSchema();
        schema.setFormat("float");
        assertThat(((FloatExample) build(schema)).getValue(), is(SAMPLE_FLOAT_PROPERTY_VALUE));
    }

    @Test
    public void shouldGenerateDouble() {
        NumberSchema schema = new NumberSchema();
        schema.setFormat("double");
        // Fix 3: the double sample must be exactly 1.1, not the float-widened 1.100000023841858
        assertThat(((DoubleExample) build(schema)).getValue(), is(1.1));
        assertThat(SAMPLE_DOUBLE_PROPERTY_VALUE, is(1.1));
    }

    @Test
    public void shouldGenerateNoFormatNumber() {
        NumberSchema schema = new NumberSchema();
        schema.setFormat(null);
        assertThat(((DecimalExample) build(schema)).getValue(), is(new BigDecimal(SAMPLE_DECIMAL_PROPERTY_VALUE)));
    }

    @Test
    public void shouldUseNoFormatNumberDefault() {
        // Fix 1: a no-format number with a default must use the default
        NumberSchema schema = new NumberSchema();
        schema.setFormat(null);
        schema.setDefault(new BigDecimal("3.14"));
        assertThat(((DecimalExample) build(schema)).getValue(), is(new BigDecimal("3.14")));
    }

    @Test
    public void shouldUseNoFormatNumberEnum() {
        // Fix 1: a no-format number with an enum must use the first enum value
        NumberSchema schema = new NumberSchema();
        schema.setFormat(null);
        schema.setEnum(List.of(new BigDecimal("2.5"), new BigDecimal("9.9")));
        assertThat(((DecimalExample) build(schema)).getValue(), is(new BigDecimal("2.5")));
    }

    // --- boolean ---

    @Test
    public void shouldGenerateBoolean() {
        assertThat(((BooleanExample) build(new BooleanSchema())).getValue(), is(SAMPLE_BOOLEAN_PROPERTY_VALUE));
    }

    // --- arrays ---

    @Test
    public void shouldGenerateArrayOfScalar() {
        ArraySchema schema = new ArraySchema();
        schema.setItems(new StringSchema());
        Example result = build(schema);
        assertThat(result, is(instanceOf(ArrayExample.class)));
        List<Example> items = ((ArrayExample) result).getItems();
        assertThat(items, hasSize(1));
        assertThat(((StringExample) items.get(0)).getValue(), is(SAMPLE_STRING_PROPERTY_VALUE));
    }

    @Test
    public void shouldGenerateArrayOfObject() {
        ObjectSchema item = new ObjectSchema();
        item.addProperty("name", new StringSchema());
        ArraySchema schema = new ArraySchema();
        schema.setItems(item);
        Example result = build(schema);
        assertThat(result, is(instanceOf(ArrayExample.class)));
        List<Example> items = ((ArrayExample) result).getItems();
        assertThat(items, hasSize(1));
        assertThat(items.get(0), is(instanceOf(ObjectExample.class)));
        assertThat(((ObjectExample) items.get(0)).keySet(), hasItem("name"));
    }

    // --- objects ---

    @Test
    public void shouldGenerateNestedObject() {
        ObjectSchema inner = new ObjectSchema();
        inner.addProperty("city", new StringSchema());
        ObjectSchema schema = new ObjectSchema();
        schema.addProperty("name", new StringSchema());
        schema.addProperty("address", inner);
        Example result = build(schema);
        assertThat(result, is(instanceOf(ObjectExample.class)));
        ObjectExample object = (ObjectExample) result;
        assertThat(object.keySet(), hasItems("name", "address"));
        assertThat(object.get("address"), is(instanceOf(ObjectExample.class)));
        assertThat(((ObjectExample) object.get("address")).keySet(), hasItem("city"));
    }

    // --- additionalProperties ---

    @Test
    public void shouldGenerateAdditionalPropertiesFromSchema() {
        ObjectSchema schema = new ObjectSchema();
        schema.setAdditionalProperties(new StringSchema());
        Example result = build(schema);
        assertThat(result, is(instanceOf(ObjectExample.class)));
        ObjectExample object = (ObjectExample) result;
        assertThat(object.keySet(), hasItems("additionalProp1", "additionalProp2", "additionalProp3"));
    }

    @Test
    public void shouldGenerateEmptyObjectForAdditionalPropertiesTrue() {
        ObjectSchema schema = new ObjectSchema();
        schema.setAdditionalProperties(Boolean.TRUE);
        Example result = build(schema);
        assertThat(result, is(instanceOf(ObjectExample.class)));
    }

    // --- body of a plain object ---

    @Test
    public void shouldGiveAPlainObjectNoExampleExceptAsABody() throws Exception {
        assertThat(build(new ObjectSchema()), is(nullValue()));
        assertThat(json(fromBodySchema(new ObjectSchema(), NO_DEFINITIONS, staticValues(), Direction.RESPONSE, null)), is("{}"));
    }

    @Test
    public void shouldGiveABodyThatRefersToAPlainObjectAnEmptyObject() throws Exception {
        Map<String, Schema> definitions = Map.of("Anything", new ObjectSchema());
        assertThat(json(fromBodySchema(new Schema<>().$ref("#/components/schemas/Anything"), definitions, staticValues(), Direction.RESPONSE, null)), is("{}"));
    }

    @Test
    public void shouldGiveNoMinimalObjectBodyWhenASchemaForOtherPropertiesCouldRejectItsEmptyValues() {
        Schema<?> patterns = new ObjectSchema().required(List.of("x-id"));
        patterns.setPatternProperties(Map.of("^x-", new BooleanSchema()));
        assertThat(fromBodySchema(patterns, NO_DEFINITIONS, staticValues(), Direction.RESPONSE, null), is(nullValue()));
        Schema<?> additional = new ObjectSchema().required(List.of("a")).additionalProperties(new ObjectSchema().required(List.of("b")));
        assertThat(fromBodySchema(additional, NO_DEFINITIONS, staticValues(), Direction.RESPONSE, null), is(nullValue()));
    }

    @Test
    public void shouldChargeNothingForAPlainObjectBodyWithMoreMinPropertiesThanTheRunAllows() {
        // 60,000 and 99,999 fit the run's 100,000 values but not its 1,000,000 characters of names
        for (int minProperties : new int[]{60_000, 99_999, 1_000_000_000}) {
            GenerationOptions options = GenerationOptions.forImport(staticValues(), 2_000_000, 20_000_000);
            assertThat(fromBodySchema(new ObjectSchema().minProperties(minProperties), NO_DEFINITIONS, options, Direction.RESPONSE, null), is(nullValue()));
            // only the one value fromSchema counts for the schema itself
            assertThat(options.getImportTotal().getNodes(), is(1L));
            assertThat(options.getImportTotal().getCharacters(), is(0L));
        }
    }

    @Test
    public void shouldRefuseAPlainObjectWhoseNamesWouldNotFitWithoutBuildingThem() {
        for (int minProperties : new int[]{60_000, 99_999}) {
            Schema<?> schema = new ObjectSchema().minProperties(minProperties);
            minimalObject(schema, NO_DEFINITIONS, staticValues());
            long least = Long.MAX_VALUE;
            for (int attempt = 0; attempt < 3; attempt++) {
                long before = AllocationMeasurement.allocatedBytes();
                assertThat(minimalObject(schema, NO_DEFINITIONS, staticValues()), is(nullValue()));
                least = Math.min(least, AllocationMeasurement.allocatedBytes() - before);
            }
            // building the names allocated about 7 MB for 60,000 and 12 MB for 99,999
            assertThat("bytes allocated refusing minProperties " + minProperties, least, lessThan(256L * 1024));
        }
    }

    @Test
    public void shouldGiveNoPlainObjectBodyThatTheImportTotalHasNoRoomFor() {
        GenerationOptions options = GenerationOptions.forImport(staticValues(), 5, 1_000);
        assertThat(fromBodySchema(new ObjectSchema().minProperties(10), NO_DEFINITIONS, options, Direction.RESPONSE, null), is(nullValue()));
        assertThat(options.getImportTotal().getNodes(), is(1L));
    }

    @Test
    public void shouldGiveAnObjectThatAllowsOtherPropertiesItsRequiredAndMinPropertiesAsABody() throws Exception {
        assertThat(json(body(new ObjectSchema().additionalProperties(true).required(List.of("a")))), is("{\"a\":{}}"));
        assertThat(json(body(new ObjectSchema().additionalProperties(true).minProperties(2))), is("{\"additionalProp1\":{},\"additionalProp2\":{}}"));
        JsonSchema openApi31 = new JsonSchema();
        openApi31.addType("object");
        openApi31.setRequired(List.of("a"));
        openApi31.setMinProperties(2);
        assertThat(json(body(openApi31)), is("{\"a\":{},\"additionalProp1\":{}}"));
        // an object with nothing to meet keeps the {} it already gave
        assertThat(json(body(new ObjectSchema().additionalProperties(true))), is("{}"));
        assertThat(json(body(new ObjectSchema().additionalProperties(false))), is("{}"));
    }

    @Test
    public void shouldGiveNoBodyForAnObjectWithNoPropertiesThatAllowsNoOtherPropertyButNeedsSome() {
        assertThat(body(new ObjectSchema().additionalProperties(false).required(List.of("a"))), is(nullValue()));
        assertThat(body(new ObjectSchema().additionalProperties(false).minProperties(1)), is(nullValue()));
        JsonSchema none = new JsonSchema();
        none.setBooleanSchemaValue(false);
        assertThat(body(new ObjectSchema().additionalProperties(none).required(List.of("a"))), is(nullValue()));
    }

    @Test
    public void shouldValueTheRequiredAndMinPropertiesOfAMapFromItsValueSchema() throws Exception {
        assertThat(json(body(new MapSchema().additionalProperties(new StringSchema()).required(List.of("id")))), is("{\"id\":\"some_string_value\"}"));
        assertThat(json(body(new MapSchema().additionalProperties(new IntegerSchema()).required(List.of("id")).minProperties(2))), is("{\"id\":0,\"additionalProp1\":0}"));
        assertThat(json(body(new MapSchema().additionalProperties(new StringSchema()).required(List.of("id")).maxProperties(1))), is("{\"id\":\"some_string_value\"}"));
        // a value schema that generates nothing but allows {}
        assertThat(json(body(new MapSchema().additionalProperties(new Schema<>()).minProperties(2))), is("{\"additionalProp1\":{},\"additionalProp2\":{}}"));
        assertThat(json(body(new MapSchema().additionalProperties(new ObjectSchema()).required(List.of("id")))), is("{\"id\":{}}"));
        // a map whose generated body already meets its bounds keeps it
        assertThat(json(body(new MapSchema().additionalProperties(new IntegerSchema()).minProperties(2))), is("{\"additionalProp1\":0,\"additionalProp2\":0,\"additionalProp3\":0}"));
    }

    @Test
    public void shouldGiveNoBodyForAMapWhoseValueSchemaGivesNoValidValue() {
        Schema<?> requiredByValue = new ObjectSchema().additionalProperties(true).required(List.of("b"));
        assertThat(body(new MapSchema().additionalProperties(requiredByValue).required(List.of("a"))), is(nullValue()));
        assertThat(body(new MapSchema().additionalProperties(new ObjectSchema().not(new ObjectSchema())).required(List.of("a"))), is(nullValue()));
        assertThat(body(new MapSchema().additionalProperties(new Schema<>().required(List.of("b"))).required(List.of("a"))), is(nullValue()));
        assertThat(body(new MapSchema().additionalProperties(new Schema<>().minProperties(1)).required(List.of("a"))), is(nullValue()));
    }

    @Test
    public void shouldChargeTheImportTotalOnlyForTheMinimalObjectThatReplacesAMapBody() throws Exception {
        Schema<?> schema = new MapSchema().additionalProperties(new StringSchema()).required(List.of("id"));
        GenerationOptions replaced = GenerationOptions.forImport(staticValues(), 1_000, 1_000);
        assertThat(json(fromBodySchema(schema, NO_DEFINITIONS, replaced, Direction.RESPONSE, null)), is("{\"id\":\"some_string_value\"}"));
        GenerationOptions minimalOnly = GenerationOptions.forImport(staticValues(), 1_000, 1_000);
        minimalObject(schema, NO_DEFINITIONS, minimalOnly, Direction.RESPONSE, null);
        assertThat(replaced.getImportTotal().getNodes(), is(minimalOnly.getImportTotal().getNodes()));
        assertThat(replaced.getImportTotal().getCharacters(), is(minimalOnly.getImportTotal().getCharacters()));
        // the object and its one value, and the name "id" with the value "some_string_value"
        assertThat(minimalOnly.getImportTotal().getNodes(), is(2L));
        assertThat(minimalOnly.getImportTotal().getCharacters(), is(19L));
    }

    @Test
    public void shouldTakeBackWhatAMinimalObjectChargedWhenAValueCannotBeMade() {
        GenerationOptions options = GenerationOptions.forImport(staticValues(), 1_000, 1_000);
        Schema<?> requiredByValue = new ObjectSchema().additionalProperties(true).required(List.of("b"));
        assertThat(minimalObject(new MapSchema().additionalProperties(requiredByValue).required(List.of("a")), NO_DEFINITIONS, options, Direction.RESPONSE, null), is(nullValue()));
        assertThat(options.getImportTotal().getNodes(), is(0L));
        assertThat(options.getImportTotal().getCharacters(), is(0L));
    }

    private static Example body(Schema<?> schema) {
        return fromBodySchema(schema, NO_DEFINITIONS, staticValues(), Direction.RESPONSE, null);
    }

    @Test
    public void shouldGiveNoBodyForAnObjectWithAConstraintTheMinimalObjectCouldBreak() {
        assertThat(fromBodySchema(new ObjectSchema().not(new ObjectSchema()), NO_DEFINITIONS, staticValues(), Direction.RESPONSE, null), is(nullValue()));
        assertThat(fromBodySchema(new ObjectSchema().minProperties(2).maxProperties(1), NO_DEFINITIONS, staticValues(), Direction.RESPONSE, null), is(nullValue()));
    }

    @Test
    public void shouldFitAPlainObjectWhoseRequiredNamesLookGeneratedIntoExactlyItsNamesCharacters() throws Exception {
        Object[][] cases = {
            {List.of("additionalProp1"), null, "{\"additionalProp1\":{}}"},
            {List.of("additionalProp1", "additionalProp2"), null, "{\"additionalProp1\":{},\"additionalProp2\":{}}"},
            {List.of("additionalProp2"), 3, "{\"additionalProp2\":{},\"additionalProp1\":{},\"additionalProp3\":{}}"},
            {List.of("id", "additionalProp1"), 4, "{\"additionalProp1\":{},\"id\":{},\"additionalProp2\":{},\"additionalProp3\":{}}"},
            {List.of("additionalProp9"), 11, "{\"additionalProp9\":{},\"additionalProp1\":{},\"additionalProp2\":{},\"additionalProp3\":{},\"additionalProp4\":{},"
                + "\"additionalProp5\":{},\"additionalProp6\":{},\"additionalProp7\":{},\"additionalProp8\":{},\"additionalProp10\":{},\"additionalProp11\":{}}"},
            {List.of("additionalProp3", "additionalProp99"), 3, "{\"additionalProp3\":{},\"additionalProp99\":{},\"additionalProp1\":{}}"},
            // the generated names reach two digits: a required additionalProp9 is skipped, other names are not
            {List.of("additionalProp9"), 10, "{\"additionalProp9\":{},\"additionalProp1\":{},\"additionalProp2\":{},\"additionalProp3\":{},\"additionalProp4\":{},\"additionalProp5\":{},\"additionalProp6\":{},\"additionalProp7\":{},\"additionalProp8\":{},\"additionalProp10\":{}}"},
            {List.of("id"), 10, "{\"id\":{},\"additionalProp1\":{},\"additionalProp2\":{},\"additionalProp3\":{},\"additionalProp4\":{},\"additionalProp5\":{},\"additionalProp6\":{},\"additionalProp7\":{},\"additionalProp8\":{},\"additionalProp9\":{}}"},
            // the taken indices are walked in order, though swagger sorts additionalProp10 before additionalProp9
            {List.of("additionalProp10", "additionalProp9"), 11, "{\"additionalProp10\":{},\"additionalProp9\":{},\"additionalProp1\":{},\"additionalProp2\":{},\"additionalProp3\":{},\"additionalProp4\":{},\"additionalProp5\":{},\"additionalProp6\":{},\"additionalProp7\":{},\"additionalProp8\":{},\"additionalProp11\":{}}"},
            // a leading zero or a non-digit is not a generated name, so additionalProp9 is still generated
            {List.of("additionalProp09"), 10, "{\"additionalProp09\":{},\"additionalProp1\":{},\"additionalProp2\":{},\"additionalProp3\":{},\"additionalProp4\":{},\"additionalProp5\":{},\"additionalProp6\":{},\"additionalProp7\":{},\"additionalProp8\":{},\"additionalProp9\":{}}"},
            {List.of("additionalProp1/"), 10, "{\"additionalProp1/\":{},\"additionalProp1\":{},\"additionalProp2\":{},\"additionalProp3\":{},\"additionalProp4\":{},\"additionalProp5\":{},\"additionalProp6\":{},\"additionalProp7\":{},\"additionalProp8\":{},\"additionalProp9\":{}}"},
            // a sign, a leading zero or no digits: kept as required names, in swagger's sorted order
            {List.of("additionalProp01", "additionalProp+2", "additionalProp"), 5, "{\"additionalProp\":{},\"additionalProp+2\":{},\"additionalProp01\":{},\"additionalProp1\":{},\"additionalProp2\":{}}"},
        };
        for (Object[] testCase : cases) {
            @SuppressWarnings("unchecked")
            Schema<?> schema = new ObjectSchema().required((List<String>) testCase[0]).minProperties((Integer) testCase[1]);
            ObjectExample unbounded = minimalObject(schema, NO_DEFINITIONS, staticValues());
            assertThat(json(unbounded), is(testCase[2]));
            long nodes = unbounded.keySet().size() + 1L;
            long characters = unbounded.keySet().stream().mapToLong(String::length).sum();

            GenerationOptions exact = GenerationOptions.forImport(staticValues(), nodes, characters);
            assertThat(testCase[0] + " in " + characters + " characters", json(minimalObject(schema, NO_DEFINITIONS, exact)), is(testCase[2]));
            assertThat(exact.getImportTotal().getNodes(), is(nodes));
            assertThat(exact.getImportTotal().getCharacters(), is(characters));

            GenerationOptions oneShort = GenerationOptions.forImport(staticValues(), nodes, characters - 1);
            assertThat(testCase[0] + " in " + (characters - 1) + " characters", minimalObject(schema, NO_DEFINITIONS, oneShort), is(nullValue()));
            assertThat(oneShort.getImportTotal().getNodes(), is(0L));
            assertThat(oneShort.getImportTotal().getCharacters(), is(0L));
        }
    }

    @Test
    public void shouldBoundAPlainObjectWithManyRequiredGeneratedNamesExactly() throws Exception {
        List<String> required = new ArrayList<>();
        for (int i = 20_000; i > 0; i--) {
            required.add("additionalProp" + i);
        }
        Schema<?> schema = new ObjectSchema().required(required).minProperties(30_000);
        ObjectExample unbounded = minimalObject(schema, NO_DEFINITIONS, staticValues());
        assertThat(unbounded.keySet().size(), is(30_000));
        assertThat(unbounded.keySet().contains("additionalProp30000"), is(true));
        long characters = unbounded.keySet().stream().mapToLong(String::length).sum();

        GenerationOptions exact = GenerationOptions.forImport(staticValues(), 30_001, characters);
        assertThat(minimalObject(schema, NO_DEFINITIONS, exact), is(notNullValue()));
        assertThat(exact.getImportTotal().getCharacters(), is(characters));
        assertThat(minimalObject(schema, NO_DEFINITIONS, GenerationOptions.forImport(staticValues(), 30_001, characters - 1)), is(nullValue()));

        // far more values than the run allows: refused, charging nothing, without building a name
        GenerationOptions options = GenerationOptions.forImport(staticValues(), 2_000_000, 20_000_000);
        assertThat(minimalObject(new ObjectSchema().required(required).minProperties(Integer.MAX_VALUE), NO_DEFINITIONS, options), is(nullValue()));
        assertThat(options.getImportTotal().getNodes(), is(0L));
        assertThat(options.getImportTotal().getCharacters(), is(0L));
    }

    // --- composition ---

    @Test
    public void shouldMergeAllOfObjects() {
        ObjectSchema a = new ObjectSchema();
        a.addProperty("x", new StringSchema());
        ObjectSchema b = new ObjectSchema();
        b.addProperty("y", new IntegerSchema());
        ComposedSchema schema = new ComposedSchema();
        schema.addAllOfItem(a);
        schema.addAllOfItem(b);
        Example result = build(schema);
        assertThat(result, is(instanceOf(ObjectExample.class)));
        assertThat(((ObjectExample) result).keySet(), hasItems("x", "y"));
    }

    @Test
    public void shouldUseFirstAnyOfMember() {
        ComposedSchema schema = new ComposedSchema();
        StringSchema first = new StringSchema();
        first.setDefault("anyOf-first");
        schema.addAnyOfItem(first);
        schema.addAnyOfItem(new IntegerSchema());
        Example result = build(schema);
        assertThat(result, is(instanceOf(StringExample.class)));
        assertThat(((StringExample) result).getValue(), is("anyOf-first"));
    }

    @Test
    public void shouldUseFirstOneOfMember() {
        ComposedSchema schema = new ComposedSchema();
        StringSchema first = new StringSchema();
        first.setDefault("oneOf-first");
        schema.addOneOfItem(first);
        schema.addOneOfItem(new IntegerSchema());
        Example result = build(schema);
        assertThat(result, is(instanceOf(StringExample.class)));
        assertThat(((StringExample) result).getValue(), is("oneOf-first"));
    }

    // --- OAS 3.1 type arrays ---

    @Test
    public void shouldGenerateForOas31NullableTypeArray() {
        // type: [string, "null"] — pick the first non-null type (string)
        Schema<?> schema = new Schema<>();
        schema.setTypes(new java.util.LinkedHashSet<>(List.of("string", "null")));
        Example result = build(schema);
        assertThat(result, is(instanceOf(StringExample.class)));
        assertThat(((StringExample) result).getValue(), is(SAMPLE_STRING_PROPERTY_VALUE));
    }

    @Test
    public void shouldHonourPatternForOas31TypeArrayString() {
        // type: [string] with a pattern — the OAS 3.1 type-array path must honour the pattern
        // with the same priority as the typed StringSchema path
        Schema<?> schema = new Schema<>();
        schema.setTypes(new java.util.LinkedHashSet<>(List.of("string")));
        schema.setPattern("[A-Z]{2}\\d{3}");
        Example result = build(schema);
        assertThat(((StringExample) result).getValue(), matchesPattern("[A-Z]{2}\\d{3}"));
    }

    // --- circular references ---

    @Test
    public void shouldTerminateOnCircularRef() {
        // node -> { self: $ref node } must not StackOverflow; it terminates and yields an object
        ObjectSchema node = new ObjectSchema();
        Schema<?> selfRef = new Schema<>();
        selfRef.set$ref("#/components/schemas/node");
        node.addProperty("self", selfRef);
        Map<String, Schema> definitions = new HashMap<>();
        definitions.put("node", node);

        Example result = fromSchema(node, definitions, staticValues());

        // terminates without StackOverflow (the forward/circular ref is logged and dropped)
        assertThat(result, is(instanceOf(ObjectExample.class)));
    }

    // --- JSON-Schema constraints (minItems/maxItems, pattern, exclusive bounds, time, minProperties) ---

    @Test
    public void shouldEmitMinItemsArrayItems() {
        ArraySchema schema = new ArraySchema();
        schema.setItems(new StringSchema());
        schema.setMinItems(3);
        Example result = build(schema);
        assertThat(result, is(instanceOf(ArrayExample.class)));
        assertThat(((ArrayExample) result).getItems(), hasSize(3));
    }

    @Test
    public void shouldHonourALargeMinItems() {
        ArraySchema schema = new ArraySchema();
        schema.setItems(new StringSchema());
        schema.setMinItems(1000);
        Example result = build(schema);
        assertThat(((ArrayExample) result).getItems(), hasSize(1000));
    }

    @Test
    public void shouldFailWithoutGeneratingAMinItemsAboveTheValuesLeft() {
        ArraySchema schema = new ArraySchema();
        schema.setItems(new StringSchema());
        schema.setMinItems(100);
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class,
            () -> fromSchema(schema, NO_DEFINITIONS, new GenerationOptions(null, null, Boolean.FALSE, 50, 1_000_000)));
        assertThat(tooLarge.getMessage(), containsString("exceeds the limit of 50 values"));
    }

    @Test
    public void shouldHonourMaxItemsBelowOne() {
        ArraySchema schema = new ArraySchema();
        schema.setItems(new StringSchema());
        schema.setMaxItems(0);
        Example result = build(schema);
        // maxItems 0 => an empty array, handled gracefully (no items, not a single default item)
        assertThat(((ArrayExample) result).getItems(), is(anyOf(nullValue(), empty())));
    }

    @Test
    public void shouldGenerateStringMatchingPattern() {
        StringSchema schema = new StringSchema();
        schema.setPattern("[A-Z]{3}-\\d{4}");
        Example result = build(schema);
        String value = ((StringExample) result).getValue();
        assertThat(value, matchesPattern("[A-Z]{3}-\\d{4}"));
    }

    @Test
    public void shouldFallBackWhenPatternCannotBeGenerated() {
        StringSchema schema = new StringSchema();
        // an invalid/unsupported regex must not fail generation — fall back to the default sample
        schema.setPattern("[unterminated");
        Example result = build(schema);
        assertThat(((StringExample) result).getValue(), is(SAMPLE_STRING_PROPERTY_VALUE));
    }

    @Test
    public void shouldGenerateValidTimeFormatString() {
        StringSchema schema = new StringSchema();
        schema.setFormat("time");
        Example result = build(schema);
        assertThat(((StringExample) result).getValue(), matchesPattern("\\d{2}:\\d{2}:\\d{2}"));
    }

    @Test
    public void shouldRespectExclusiveMinimumOas30() {
        NumberSchema schema = new NumberSchema();
        schema.setMinimum(new BigDecimal("10"));
        schema.setExclusiveMinimum(true);
        Example result = build(schema);
        assertThat(((DecimalExample) result).getValue(), is(greaterThan(new BigDecimal("10"))));
    }

    @Test
    public void shouldRespectExclusiveMinimumOas31() {
        NumberSchema schema = new NumberSchema();
        schema.setExclusiveMinimumValue(new BigDecimal("10"));
        Example result = build(schema);
        assertThat(((DecimalExample) result).getValue(), is(greaterThan(new BigDecimal("10"))));
    }

    @Test
    public void shouldRespectExclusiveMaximumInteger() {
        IntegerSchema schema = new IntegerSchema();
        schema.setExclusiveMaximumValue(new BigDecimal("5"));
        schema.setMinimum(new BigDecimal("0"));
        Example result = build(schema);
        assertThat(((IntegerExample) result).getValue(), is(lessThan(5)));
    }

    @Test
    public void shouldEmitMinPropertiesForAdditionalProperties() {
        ObjectSchema schema = new ObjectSchema();
        schema.setAdditionalProperties(new StringSchema());
        schema.setMinProperties(5);
        Example result = build(schema);
        assertThat(result, is(instanceOf(ObjectExample.class)));
        assertThat(((ObjectExample) result).keySet(), hasSize(5));
    }

    @Test
    public void shouldEmitMinPropertiesUpToCap() {
        ObjectSchema schema = new ObjectSchema();
        schema.setAdditionalProperties(new StringSchema());
        schema.setMinProperties(8);
        Example result = build(schema);
        // within the property cap (10), so the constraint is fully satisfied
        assertThat(((ObjectExample) result).keySet(), hasSize(8));
    }

    @Test
    public void shouldRespectExclusiveMinimumInt64WithoutTruncation() {
        IntegerSchema schema = new IntegerSchema();
        schema.setFormat("int64");
        // a bound beyond the int range must not be truncated by the static-mode clamp
        schema.setExclusiveMinimumValue(new BigDecimal("3000000000"));
        Example result = build(schema);
        assertThat(((LongExample) result).getValue(), is(greaterThan(3000000000L)));
    }

    // --- enum declared without a type (a plain Schema) ---

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Schema untypedEnum(String inferredType, Object... members) {
        Schema schema = new Schema<>().type(inferredType);
        schema.setEnum(Arrays.asList(members));
        return schema;
    }

    @Test
    public void shouldGenerateFirstMemberOfUntypedStringEnum() {
        assertThat(((StringExample) build(untypedEnum("string", "HTTP_1_1", "HTTP_2", "HTTP_3"))).getValue(), is("HTTP_1_1"));
    }

    @Test
    public void shouldGenerateFirstMemberOfUntypedIntegerEnumNotASampleNumber() {
        // the parser may type an untyped enum from its members, e.g. "number" for [1, 2]
        assertThat(((IntegerExample) build(untypedEnum("number", 1, 2))).getValue(), is(1));
        assertThat(((IntegerExample) build(untypedEnum(null, 7))).getValue(), is(7));
    }

    @Test
    public void shouldGenerateFirstMemberOfUntypedBooleanEnum() {
        assertThat(((BooleanExample) build(untypedEnum("boolean", false))).getValue(), is(false));
    }

    @Test
    public void shouldSkipNullMembersOfUntypedNullableEnum() {
        Schema<?> schema = untypedEnum(null, null, "ACTIVE", "INACTIVE");
        schema.setNullable(true);
        assertThat(((StringExample) build(schema)).getValue(), is("ACTIVE"));
    }

    @Test
    public void shouldGenerateNoExampleForUntypedEnumOfOnlyNull() {
        assertThat(build(untypedEnum(null, (Object) null)), is(nullValue()));
    }

    @Test
    public void shouldGenerateFirstMemberOfUntypedObjectEnumAsAnObject() {
        Example example = build(untypedEnum(null, Map.of("k", 1)));
        assertThat(((IntegerExample) ((ObjectExample) example).get("k")).getValue(), is(1));
    }

    @Test
    public void shouldSkipNullMembersOfTypedNullableEnums() throws Exception {
        StringSchema string = new StringSchema();
        string.setEnum(Arrays.asList(null, "z"));
        assertThat(((StringExample) build(string)).getValue(), is("z"));

        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd");
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        DateSchema date = new DateSchema();
        date.setEnum(Arrays.asList(null, format.parse("2020-01-02")));
        assertThat(((StringExample) build(date)).getValue(), is("2020-01-02"));

        IntegerSchema integer = new IntegerSchema();
        integer.setEnum(Arrays.asList(null, 5));
        assertThat(build(integer).asString(), is("5"));
    }

    @Test
    public void shouldGenerateFirstMemberOfBinaryEnumAsText() {
        // the parser holds a format: binary enum member as the bytes of the value as written
        BinarySchema binary = new BinarySchema();
        binary.setEnum(List.of("abc".getBytes(StandardCharsets.UTF_8)));
        assertThat(((StringExample) build(binary)).getValue(), is("abc"));
    }

    @Test
    public void shouldLeaveUntypedSchemaWithoutEnumUnchanged() {
        // only an enum gives a plain Schema an example; a bare type string or an items-less array does not
        assertThat(build(new Schema<>().type("string")), is(nullValue()));
        assertThat(build(new Schema<>().type("array")), is(nullValue()));
    }

    // --- a typed enum gives one of its members, in the schema's type ---

    private static final ObjectMapper EXAMPLE_JSON = new ObjectMapper().registerModule(new SimpleModule().addSerializer(new JsonNodeExampleSerializer()));

    private static String json(Example example) throws Exception {
        return EXAMPLE_JSON.writeValueAsString(example);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static <T extends Schema> T withEnum(T schema, Object... members) {
        schema.setEnum(Arrays.asList(members));
        return schema;
    }

    private static Example buildRealistic(Schema<?> schema, long seed) {
        return fromSchema(schema, NO_DEFINITIONS, new GenerationOptions(seed, null, Boolean.TRUE));
    }

    @Test
    public void shouldGenerateMemberOfBooleanEnum() {
        assertThat(((BooleanExample) build(withEnum(new BooleanSchema(), false))).getValue(), is(false));
        assertThat(((BooleanExample) build(withEnum(new BooleanSchema(), null, false))).getValue(), is(false));
        for (long seed = 0; seed < 10; seed++) {
            assertThat(((BooleanExample) buildRealistic(withEnum(new BooleanSchema(), false), seed)).getValue(), is(false));
        }
    }

    @Test
    public void shouldGenerateMemberOfArrayEnum() throws Exception {
        ArraySchema array = withEnum(new ArraySchema().items(new IntegerSchema()), new ObjectMapper().readTree("[1,2]"));
        assertThat(json(build(array)), is("[1,2]"));
        assertThat(json(buildRealistic(array, 42L)), is("[1,2]"));
    }

    @Test
    public void shouldGenerateMemberOfObjectEnum() throws Exception {
        ObjectSchema withProperties = withEnum(new ObjectSchema(), new ObjectMapper().readTree("{\"a\":\"x\",\"b\":2}"));
        withProperties.addProperty("a", new StringSchema());
        assertThat(json(build(withProperties)), is("{\"a\":\"x\",\"b\":2}"));
        assertThat(json(buildRealistic(withProperties, 42L)), is("{\"a\":\"x\",\"b\":2}"));

        assertThat(json(build(withEnum(new ObjectSchema(), new ObjectMapper().readTree("{\"k\":1}")))), is("{\"k\":1}"));
    }

    @Test
    public void shouldNotAddAdditionalPropertiesToObjectEnumMember() throws Exception {
        ObjectSchema map = withEnum(new ObjectSchema(), new ObjectMapper().readTree("{\"k\":1}"));
        map.setAdditionalProperties(new IntegerSchema());
        assertThat(json(build(map)), is("{\"k\":1}"));
        MapSchema mapSchema = withEnum(new MapSchema(), new ObjectMapper().readTree("{\"k\":1}"));
        mapSchema.setAdditionalProperties(new IntegerSchema());
        assertThat(json(build(mapSchema)), is("{\"k\":1}"));
    }

    @Test
    public void shouldGenerateMemberOfByteEnumAsText() {
        // the parser holds a format: byte enum member as the bytes its base64 text decodes to
        ByteArraySchema bytes = withEnum(new ByteArraySchema(), (Object) "hello".getBytes(StandardCharsets.UTF_8));
        assertThat(((StringExample) build(bytes)).getValue(), is("aGVsbG8="));
        assertThat(((StringExample) buildRealistic(bytes, 42L)).getValue(), is("aGVsbG8="));
    }

    @Test
    public void shouldKeepSecondsOfDateTimeEnumMember() {
        DateTimeSchema dateTime = withEnum(new DateTimeSchema(), OffsetDateTime.parse("2020-01-01T00:00:00Z"));
        assertThat(((StringExample) build(dateTime)).getValue(), is("2020-01-01T00:00:00Z"));
        DateTimeSchema withFraction = withEnum(new DateTimeSchema(), OffsetDateTime.parse("2020-01-01T10:20:30.500+01:00"));
        assertThat(((StringExample) build(withFraction)).getValue(), is("2020-01-01T10:20:30.500+01:00"));
    }

    @Test
    public void shouldGenerateIntegerEnumMemberOutsideIntRange() throws Exception {
        assertThat(json(build(withEnum(new IntegerSchema(), 3000000000L))), is("3000000000"));
        assertThat(json(build(withEnum(new IntegerSchema().format("int32"), 3000000000L))), is("3000000000"));
        assertThat(json(build(withEnum(new IntegerSchema().format("int64"), 3000000000L))), is("3000000000"));
    }

    @Test
    public void shouldGenerateFloatEnumMemberThatAFloatCannotHold() throws Exception {
        assertThat(json(build(withEnum(new NumberSchema().format("float"), new BigDecimal("16777217")))), is("16777217"));
    }

    @Test
    public void shouldGenerateEnumMemberForFormatWithNoGenerator() throws Exception {
        assertThat(json(build(withEnum(new IntegerSchema().format("int16"), 5))), is("5"));
        assertThat(json(build(withEnum(new NumberSchema().format("decimal"), new BigDecimal("2.5")))), is("2.5"));
    }

    @Test
    public void shouldGenerateNoExampleForTypedEnumOfOnlyNull() throws Exception {
        assertThat(build(withEnum(new StringSchema(), (Object) null)), is(nullValue()));
        assertThat(build(withEnum(new BooleanSchema(), (Object) null)), is(nullValue()));
        assertThat(buildRealistic(withEnum(new StringSchema(), (Object) null), 42L), is(nullValue()));
        ObjectSchema parent = new ObjectSchema();
        parent.addProperty("onlyNull", withEnum(new IntegerSchema(), (Object) null));
        parent.addProperty("name", new StringSchema());
        ObjectExample example = (ObjectExample) build(parent);
        assertThat(example.get("onlyNull"), is(nullValue()));
        assertThat(json(example), is("{\"name\":\"some_string_value\"}"));
    }

    @Test
    public void shouldKeepGeneratedValueThatIsAlreadyAnEnumMember() throws Exception {
        // unchanged from before: a value already in the enum is not replaced by the first member
        assertThat(((BooleanExample) build(withEnum(new BooleanSchema(), false, true))).getValue(), is(true));
        Example doubleExample = build(withEnum(new NumberSchema().format("double"), new BigDecimal("1")));
        assertThat(doubleExample, is(instanceOf(DoubleExample.class)));
        assertThat(json(doubleExample), is("1.0"));
        Example floatExample = build(withEnum(new NumberSchema().format("float"), new BigDecimal("0.1")));
        assertThat(floatExample, is(instanceOf(FloatExample.class)));
        assertThat(json(floatExample), is("0.1"));
        StringSchema withDefault = withEnum(new StringSchema(), "a", "b");
        withDefault.setDefault("b");
        assertThat(((StringExample) build(withDefault)).getValue(), is("b"));
    }

    @Test
    public void shouldDrawTheSameRealisticValuesAfterAnEnumAsWithoutIt() throws Exception {
        // the enum property still consumes its random draw, so the values after it do not move
        ObjectSchema withEnum = new ObjectSchema();
        withEnum.addProperty("flag", withEnum(new BooleanSchema(), false));
        withEnum.addProperty("pair", withEnum(new ArraySchema().items(new IntegerSchema()), new ObjectMapper().readTree("[1,2]")));
        ObjectSchema counts = withEnum(new ObjectSchema(), new ObjectMapper().readTree("{\"k\":\"v\"}"));
        counts.setAdditionalProperties(new StringSchema());
        withEnum.addProperty("counts", counts);
        ObjectSchema never = withEnum(new ObjectSchema(), (Object) null);
        never.setAdditionalProperties(new StringSchema());
        withEnum.addProperty("never", never);
        withEnum.addProperty("fixed", new StringSchema()._const("c"));
        withEnum.addProperty("name", new StringSchema());
        ObjectSchema withoutEnum = new ObjectSchema();
        withoutEnum.addProperty("flag", new BooleanSchema());
        withoutEnum.addProperty("pair", new ArraySchema().items(new IntegerSchema()));
        withoutEnum.addProperty("counts", new ObjectSchema().additionalProperties(new StringSchema()));
        withoutEnum.addProperty("never", new ObjectSchema().additionalProperties(new StringSchema()));
        withoutEnum.addProperty("fixed", new StringSchema());
        withoutEnum.addProperty("name", new StringSchema());

        ObjectExample enumExample = (ObjectExample) buildRealistic(withEnum, 7L);
        ObjectExample plainExample = (ObjectExample) buildRealistic(withoutEnum, 7L);

        assertThat(json(enumExample), startsWith("{\"flag\":false,\"pair\":[1,2],\"counts\":{\"k\":\"v\"},\"fixed\":\"c\","));
        assertThat(((StringExample) enumExample.get("name")).getValue(), is(((StringExample) plainExample.get("name")).getValue()));
    }

    @Test
    public void shouldKeepNestedNullOfEnumMember() throws Exception {
        ObjectSchema typed = withEnum(new ObjectSchema(), new ObjectMapper().readTree("{\"a\":null,\"b\":[null,1]}"));
        assertThat(json(build(typed)), is("{\"a\":null,\"b\":[null,1]}"));
        ArraySchema array = withEnum(new ArraySchema().items(new StringSchema()), new ObjectMapper().readTree("[null,\"x\"]"));
        assertThat(json(build(array)), is("[null,\"x\"]"));
        assertThat(json(build(untypedEnum(null, new ObjectMapper().readTree("{\"a\":null}")))), is("{\"a\":null}"));
    }

    @Test
    public void shouldKeepNestedNullOfAuthorExample() throws Exception {
        ObjectSchema schema = new ObjectSchema();
        schema.addProperty("a", new StringSchema());
        schema.setExample(new ObjectMapper().readTree("{\"a\":null,\"b\":[null,1]}"));
        Example example = build(schema);
        assertThat(json(example), is("{\"a\":null,\"b\":[null,1]}"));
        // XML has no null, so the element keeps the text it had before
        assertThat(new XmlExampleSerializer().serialize(example), containsString("<a>null</a>"));
    }

    @Test
    public void shouldGenerateConstValue() throws Exception {
        assertThat(json(build(new StringSchema()._const("fixed"))), is("\"fixed\""));
        assertThat(json(build(new BooleanSchema()._const(false))), is("false"));
        assertThat(json(buildRealistic(new BooleanSchema()._const(false), 42L)), is("false"));
        assertThat(json(build(new IntegerSchema()._const(7))), is("7"));
        ObjectSchema object = new ObjectSchema();
        object.addProperty("a", new StringSchema());
        object.setConst(new ObjectMapper().readTree("{\"a\":\"x\"}"));
        assertThat(json(build(object)), is("{\"a\":\"x\"}"));
        // OpenAPI 3.1 parses a const into a JsonSchema with a type set
        JsonSchema jsonSchema = new JsonSchema();
        jsonSchema.setTypes(new java.util.LinkedHashSet<>(List.of("integer")));
        jsonSchema.setConst(5);
        assertThat(json(build(jsonSchema)), is("5"));
    }

    // --- $ref to a model that yields no example ---

    @Test
    @SuppressWarnings("rawtypes")
    public void shouldTolerateReferencedModelThatYieldsNoExample() {
        // a model with no type, properties or composition has no example; recording that must not throw
        Map<String, Schema> definitions = new HashMap<>();
        definitions.put("Untyped", new Schema<>().description("no type, no properties"));
        ObjectSchema parent = new ObjectSchema();
        parent.addProperty("first", new Schema<>().$ref("#/components/schemas/Untyped"));
        parent.addProperty("second", new Schema<>().$ref("#/components/schemas/Untyped"));
        parent.addProperty("name", new StringSchema());

        ObjectExample example = (ObjectExample) fromSchema(parent, definitions, staticValues());

        assertThat(example.get("name"), is(notNullValue()));
        assertThat(example.get("first"), is(nullValue()));
        assertThat(example.get("second"), is(nullValue()));
    }

    @Test
    public void shouldGiveAnOpenApi31FalseSchemaNoValueThoughTheParserTypesIt() {
        // swagger-parser types a boolean property schema as an object, which must not give it the value {}
        assertThat(build(typedFalse()), is(nullValue()));

        Schema<?> array = new JsonSchema().items(typedFalse());
        array.setTypes(new java.util.LinkedHashSet<>(List.of("array")));
        assertThat(((ArrayExample) build(array)).getItems(), is(empty()));
    }

    @Test
    @SuppressWarnings({"rawtypes"})
    public void shouldLeaveAnOpenApi31FalsePropertyOutOfTheObjectAndItsMaxPropertiesCount() {
        Map<String, Schema> properties = new java.util.LinkedHashMap<>();
        properties.put("none", typedFalse());
        properties.put("a", new StringSchema());
        properties.put("b", new StringSchema());
        Schema<?> object = new JsonSchema().maxProperties(2);
        object.setTypes(new java.util.LinkedHashSet<>(List.of("object")));
        object.setProperties(properties);

        ObjectExample example = (ObjectExample) build(object);

        assertThat(example.keySet(), containsInAnyOrder("a", "b"));
    }

    @Test
    public void shouldGiveNoExampleToAnObjectThatRequiresAnOpenApi31FalsePropertyButStillToAnArray() {
        Map<String, Schema> properties = new java.util.LinkedHashMap<>();
        properties.put("none", typedFalse());
        Schema<?> object = new JsonSchema().required(List.of("none"));
        object.setTypes(new java.util.LinkedHashSet<>(List.of("object")));
        object.setProperties(properties);
        assertThat(build(object), is(nullValue()));

        // required applies only to an object, so an array beside it can still be given a value
        Schema<?> array = new JsonSchema().items(new JsonSchema().types(new java.util.LinkedHashSet<>(List.of("string")))).required(List.of("none"));
        array.setTypes(new java.util.LinkedHashSet<>(List.of("array")));
        array.setProperties(properties);
        assertThat(build(array), is(instanceOf(ArrayExample.class)));
    }

    private static Schema<?> typedFalse() {
        Schema<?> schema = new JsonSchema().booleanSchemaValue(false);
        schema.setTypes(new java.util.LinkedHashSet<>(List.of("object")));
        return schema;
    }
}
