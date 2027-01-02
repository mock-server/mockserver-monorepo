package org.mockserver.validator;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.ConfigurationProperties;
import org.apache.commons.lang3.tuple.Pair;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.openapi.OpenApiContractTest;
import org.mockserver.openapi.OpenApiTrafficValidator;
import org.mockserver.serialization.ExpectationSerializer;
import org.mockserver.serialization.HttpRequestSerializer;
import org.mockserver.serialization.OpenAPIExpectationSerializer;
import org.mockserver.test.RetainedHeap;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.lessThan;
import static org.junit.Assert.assertThrows;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * The total limit on the errors of all the entries of one request, and of all the results of one traffic validation
 * or contract-test run ({@code maxJsonSchemaErrorCharacters}). Mutates system properties and measures retained heap,
 * so it runs in the sequential phase.
 */
public class BoundedValidationErrorsTest {

    private static final String KEY = "mockserver.maxJsonSchemaErrorCharacters";
    private static final String RAISE = "raise maxJsonSchemaErrorCharacters (mockserver.maxJsonSchemaErrorCharacters or MOCKSERVER_MAX_JSON_SCHEMA_ERROR_CHARACTERS) above ";

    private static final String SCHEMA = schemaWithAllowedValues(20);
    private static final String VALID_BODY = "[\"e0xxxxxxxxxx\"]";
    private static final String INVALID_BODY = listOf(200);
    private static final int OPERATIONS = 5;
    private static final int PAIRS = 50;
    private static final int LIMIT = 20_000;

    private final MockServerLogger mockServerLogger = new MockServerLogger();

    @Before
    @After
    public void resetProperty() throws Exception {
        System.clearProperty(KEY);
        clearCacheEntry(KEY);
        clearProgrammaticallySetKey(KEY);
    }

    @Test
    public void shouldKeepEveryErrorUnderTheLimit() {
        BoundedValidationErrors errors = new BoundedValidationErrors();

        errors.add("one");
        errors.addAll(Arrays.asList("two", "three"));

        assertThat(errors, contains("one", "two", "three"));
        assertThat(errors.isFull(), is(false));
    }

    @Test
    public void shouldCountTheErrorsAndEntriesPastTheLimit() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(5);
        BoundedValidationErrors errors = new BoundedValidationErrors();

        errors.add("four");
        assertThat(errors.isFull(), is(false));
        errors.add("fifth");
        assertThat(errors.isFull(), is(true));
        errors.add("sixth");
        assertThat(errors, contains("four", "fifth", "1 more error not shown, " + RAISE + "5 to show more"));

        errors.addAll(Arrays.asList("seventh", "eighth"));
        errors.notChecked(1);
        assertThat(errors, contains("four", "fifth", "3 more errors not shown and 1 more entry not checked, " + RAISE + "5 to show more"));

        errors.notChecked(2);
        assertThat(errors.get(2), is("3 more errors not shown and 3 more entries not checked, " + RAISE + "5 to show more"));
    }

    @Test
    public void shouldCountALineThatStandsForSeveralErrorsAsThatManyOnceFull() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(5);
        BoundedValidationErrors errors = new BoundedValidationErrors();

        errors.add("one", 1);
        assertThat(errors.isFull(), is(false));
        errors.add("two: 3 more errors not shown", 3);
        errors.add("three: 4 more errors not shown", 4);

        assertThat(errors, contains("one", "two: 3 more errors not shown", "4 more errors not shown, " + RAISE + "5 to show more"));
    }

    @Test
    public void shouldNotReadTheLimitWithoutErrors() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(5);
        BoundedValidationErrors errors = new BoundedValidationErrors();

        assertThat(errors.isFull(), is(false));
        assertThat(errors.isEmpty(), is(true));
    }

    @Test
    public void shouldStopCheckingExpectationsOnceTheirErrorsReachTheLimit() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(20_000);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () ->
            new ExpectationSerializer(mockServerLogger).deserializeArray(invalidEntries(200, "{\"httpRequest\":{\"body\":1},\"httpResponse\":{}}"), false));

        assertThat(failure.getMessage().length(), lessThan(100_000));
        assertThat(failure.getMessage(), containsString(" more entries not checked, " + RAISE + "20000 to show more"));
    }

    @Test
    public void shouldStopCheckingOpenAPIExpectationsOnceTheirErrorsReachTheLimit() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(1);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () ->
            new OpenAPIExpectationSerializer(mockServerLogger).deserializeArray(invalidEntries(50, "{\"specUrlOrPayload\":1}"), false));

        assertThat(failure.getMessage(), endsWith("49 more entries not checked, " + RAISE + "1 to show more" + "\n]"));
    }

    @Test
    public void shouldStopCheckingRequestsOnceTheirProblemsReachTheLimit() {
        org.mockserver.error.MockServerErrorException failure = assertThrows(org.mockserver.error.MockServerErrorException.class, () ->
            new HttpRequestSerializer(mockServerLogger).deserializeArray(invalidEntries(100, "{\"method\":1}")));

        assertThat(failure.getError().getProblems().size(), lessThan(26));
        assertThat(failure.getError().getFix(), containsString("entries were not checked"));
    }

    @Test
    public void shouldReportEveryInvalidEntryUnderTheLimit() {
        org.mockserver.error.MockServerErrorException failure = assertThrows(org.mockserver.error.MockServerErrorException.class, () ->
            new HttpRequestSerializer(mockServerLogger).deserializeArray(invalidEntries(3, "{\"method\":1}")));

        assertThat(failure.getMessage(), containsString("$[0].method"));
        assertThat(failure.getMessage(), containsString("$[2].method"));
        assertThat(failure.getMessage().contains("not checked"), is(false));
    }

    @Test
    public void shouldKeepTheErrorsOfSkippedExpectationsWithinOneLimit() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(LIMIT);
        List<String> skipped = new ArrayList<>();

        String entry = "{\"httpRequest\":{\"body\":1},\"httpResponse\":{}}";
        String wholeReport = assertThrows(IllegalArgumentException.class, () -> new ExpectationSerializer(mockServerLogger).deserialize(entry)).getMessage();

        new ExpectationSerializer(mockServerLogger).deserializeArrayDroppingInvalidEntries(
            invalidEntries(200, entry), (json, expectations) -> expectations, (json, errors) -> skipped.add(errors));

        assertThat(skipped.size(), is(200));
        // the first entry's report is kept whole, down to the last body type it names
        assertThat(skipped.get(0), is(wholeReport));
        assertThat(wholeReport, containsString("ALL_OF"));
        assertThat(characters(skipped), lessThan(2L * LIMIT + 200 * 300L));
        assertThat(skipped.get(199), endsWith(" not shown, " + RAISE + LIMIT + " to show more"));
    }

    @Test
    public void shouldKeepAWholeReportOnlyWhileTheBudgetHasCharactersLeft() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(5);
        BoundedValidationErrors.Budget budget = new BoundedValidationErrors.Budget();

        assertThat(budget.keep(""), is(""));
        assertThat(budget.keep("2 errors:\n - a\n - b"), is("2 errors:\n - a\n - b"));
        assertThat(budget.keep("1 error:\n - a"), is("1 error not shown, " + RAISE + "5 to show more"));
        assertThat(budget.keep("IllegalStateException - no report"), is("validation errors not shown, " + RAISE + "5 to show more"));
        assertThat(budget.keep(null), is((String) null));
    }

    @Test
    public void shouldCountEachErrorOfAReportThatIsNotShown() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(5);
        BoundedValidationErrors errors = new BoundedValidationErrors();

        errors.add("first");
        errors.add("3 errors:\n - a\n - b\n - c");
        errors.add("plain");

        assertThat(errors, contains("first", "4 more errors not shown, " + RAISE + "5 to show more"));
    }

    @Test
    public void shouldRecordOneNotShownLinePerContextAndField() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(5);
        BoundedValidationErrors.Budget budget = new BoundedValidationErrors.Budget();
        Object context = new Object();

        assertThat(budget.keeps(5), is(true));
        assertThat(budget.keeps(1), is(false));
        assertThat(budget.isNotShownIn(context, "headers"), is(false));
        assertThat(budget.firstNotShownIn(context, "headers"), is(true));
        assertThat(budget.isNotShownIn(context, "headers"), is(true));
        assertThat(budget.firstNotShownIn(context, "headers"), is(false));
        assertThat(budget.firstNotShownIn(context, "body"), is(true));
        assertThat(budget.firstNotShownIn(new Object(), "body"), is(true));
        assertThat(budget.notShown("2 errors:\n - a\n - b"), is("2 errors not shown, " + RAISE + "5 to show more"));
    }

    @Test
    public void shouldShareOneBudgetBetweenLists() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(5);
        BoundedValidationErrors.Budget budget = new BoundedValidationErrors.Budget();

        List<String> first = BoundedValidationErrors.within(budget, Arrays.asList("four", "fifth", "sixth"));
        List<String> second = BoundedValidationErrors.within(budget, Arrays.asList("seventh", "eighth"));
        List<String> valid = BoundedValidationErrors.within(budget, Collections.emptyList());

        assertThat(first, contains("four", "fifth", "1 more error not shown, " + RAISE + "5 to show more"));
        assertThat(second, contains("2 errors not shown, " + RAISE + "5 to show more"));
        assertThat(valid.isEmpty(), is(true));
    }

    @Test
    public void shouldKeepTheCountsOfAListThatWasAlreadyLimited() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(5);
        BoundedValidationErrors limited = new BoundedValidationErrors();
        limited.addAll(Arrays.asList("four", "fifth", "sixth", "seventh"));
        limited.notChecked(2);
        BoundedValidationErrors.Budget budget = new BoundedValidationErrors.Budget();

        List<String> spent = BoundedValidationErrors.within(budget, Collections.singletonList("abcde"));
        List<String> copied = BoundedValidationErrors.within(budget, limited);

        assertThat(spent, contains("abcde"));
        assertThat(copied, contains("4 errors not shown and 2 more entries not checked, " + RAISE + "5 to show more"));
    }

    @Test
    public void shouldOnlyAllowErrorsToBeAppended() {
        BoundedValidationErrors errors = new BoundedValidationErrors();
        errors.add("one");
        List<Runnable> changes = Arrays.asList(
            () -> errors.add(0, "two"),
            () -> errors.addAll(0, Collections.singletonList("two")),
            () -> errors.set(0, "two"),
            () -> errors.remove(0),
            () -> errors.remove("one"),
            () -> errors.removeAll(Collections.singletonList("one")),
            () -> errors.retainAll(Collections.emptyList()),
            () -> errors.removeIf(error -> true),
            () -> errors.replaceAll(error -> "two"),
            () -> errors.sort(null),
            errors::clear,
            () -> errors.subList(0, 1).set(0, "two"),
            () -> errors.subList(0, 1).clear(),
            () -> {
                java.util.Iterator<String> iterator = errors.iterator();
                iterator.next();
                iterator.remove();
            },
            () -> {
                java.util.ListIterator<String> iterator = errors.listIterator();
                iterator.next();
                iterator.set("two");
            }
        );

        for (Runnable change : changes) {
            assertThrows(UnsupportedOperationException.class, change::run);
        }
        assertThat(errors, contains("one"));
    }

    @Test
    public void shouldKeepTheErrorsOfATrafficValidationWithinOneLimitWithoutChangingAnyResult() {
        String spec = spec();
        List<Pair<HttpRequest, HttpResponse>> pairs = new ArrayList<>();
        for (int i = 0; i < PAIRS; i++) {
            String body = i % 10 == 0 ? VALID_BODY : INVALID_BODY;
            pairs.add(Pair.of(
                request("/p" + (i % OPERATIONS)).withMethod("POST").withHeader("content-type", "application/json").withBody(body),
                response().withStatusCode(200).withHeader("content-type", "application/json").withBody(body)
            ));
        }
        OpenApiTrafficValidator validator = new OpenApiTrafficValidator(mockServerLogger);

        ConfigurationProperties.maxJsonSchemaErrorCharacters(Integer.MAX_VALUE);
        List<OpenApiTrafficValidator.TrafficValidationResult> unlimited = validator.validate(spec, pairs);
        ConfigurationProperties.maxJsonSchemaErrorCharacters(LIMIT);
        List<OpenApiTrafficValidator.TrafficValidationResult> limited = validator.validate(spec, pairs);

        assertThat(passed(limited, OpenApiTrafficValidator.TrafficValidationResult::isPassed), is(passed(unlimited, OpenApiTrafficValidator.TrafficValidationResult::isPassed)));
        assertThat(passed(limited, OpenApiTrafficValidator.TrafficValidationResult::isPassed).stream().filter(passed -> passed).count(), is(5L));
        long unlimitedCharacters = 0;
        long limitedCharacters = 0;
        for (int i = 0; i < PAIRS; i++) {
            assertThat(limited.get(i).getRequestErrors().isEmpty(), is(unlimited.get(i).getRequestErrors().isEmpty()));
            assertThat(limited.get(i).getResponseErrors().isEmpty(), is(unlimited.get(i).getResponseErrors().isEmpty()));
            unlimitedCharacters += characters(unlimited.get(i).getRequestErrors()) + characters(unlimited.get(i).getResponseErrors());
            limitedCharacters += characters(limited.get(i).getRequestErrors()) + characters(limited.get(i).getResponseErrors());
        }
        assertThat(unlimitedCharacters, greaterThan(10L * LIMIT));
        assertThat(limitedCharacters, lessThan(3L * LIMIT + PAIRS * 400L));
        assertThat(limited.get(PAIRS - 1).getRequestErrors().get(0), endsWith(" not shown, " + RAISE + LIMIT + " to show more"));

        assertRetainsLessThan(400_000, () -> validator.validate(spec, pairs));
    }

    @Test
    public void shouldKeepTheErrorsOfAContractTestRunWithinOneLimitWithoutChangingAnyResult() {
        String spec = spec();
        OpenApiContractTest contractTest = new OpenApiContractTest(mockServerLogger);
        java.util.function.Function<HttpRequest, HttpResponse> sender = sent -> response().withStatusCode(200)
            .withHeader("content-type", "application/json")
            .withBody(sent.getPath().getValue().equals("/p0") ? VALID_BODY : INVALID_BODY);

        ConfigurationProperties.maxJsonSchemaErrorCharacters(Integer.MAX_VALUE);
        List<OpenApiContractTest.ContractTestResult> unlimited = contractTest.runContractTests(spec, "http://localhost", null, sender);
        ConfigurationProperties.maxJsonSchemaErrorCharacters(LIMIT);
        List<OpenApiContractTest.ContractTestResult> limited = contractTest.runContractTests(spec, "http://localhost", null, sender);

        assertThat(limited.size(), is(OPERATIONS * 10));
        assertThat(passed(limited, OpenApiContractTest.ContractTestResult::isPassed), is(passed(unlimited, OpenApiContractTest.ContractTestResult::isPassed)));
        assertThat(passed(limited, OpenApiContractTest.ContractTestResult::isPassed).stream().filter(passed -> passed).count(), is(1L));
        long unlimitedCharacters = 0;
        long limitedCharacters = 0;
        for (int i = 0; i < limited.size(); i++) {
            assertThat(limited.get(i).getValidationErrors().isEmpty(), is(unlimited.get(i).getValidationErrors().isEmpty()));
            unlimitedCharacters += characters(unlimited.get(i).getValidationErrors());
            limitedCharacters += characters(limited.get(i).getValidationErrors());
        }
        assertThat(unlimitedCharacters, greaterThan(10L * LIMIT));
        assertThat(limitedCharacters, lessThan(3L * LIMIT + limited.size() * 400L));

        assertRetainsLessThan(400_000, () -> contractTest.runContractTests(spec, "http://localhost", null, sender));
    }

    private static void assertRetainsLessThan(long bytes, Supplier<?> run) {
        run.get();
        long retained = RetainedHeap.measurePerInstance(copy -> run.get(), 6);
        assertThat(retained, lessThan(bytes));
    }

    private static <T> List<Boolean> passed(List<T> results, java.util.function.Predicate<T> passed) {
        return results.stream().map(passed::test).collect(Collectors.toList());
    }

    private static long characters(List<String> errors) {
        return errors.stream().mapToLong(String::length).sum();
    }

    private static String spec() {
        StringBuilder paths = new StringBuilder();
        for (int i = 0; i < OPERATIONS * 10; i++) {
            paths.append(i == 0 ? "" : ",").append("\"/p").append(i).append("\":{\"post\":{\"operationId\":\"op").append(i)
                .append("\",\"requestBody\":{\"content\":{\"application/json\":{\"schema\":").append(SCHEMA)
                .append("}}},\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":").append(SCHEMA)
                .append("}}}}}}");
        }
        return "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{" + paths + "}}";
    }

    private static String schemaWithAllowedValues(int enumValues) {
        StringBuilder schema = new StringBuilder("{\"type\":\"array\",\"items\":{\"type\":\"string\",\"enum\":[");
        for (int i = 0; i < enumValues; i++) {
            schema.append(i == 0 ? "" : ",").append("\"e").append(i).append("xxxxxxxxxx\"");
        }
        return schema.append("]}}").toString();
    }

    private static String listOf(int items) {
        StringBuilder payload = new StringBuilder("[");
        for (int i = 0; i < items; i++) {
            payload.append(i == 0 ? "" : ",").append("\"z\"");
        }
        return payload.append(']').toString();
    }

    private static String invalidEntries(int count, String entry) {
        StringBuilder entries = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            entries.append(i == 0 ? "" : ",").append(entry);
        }
        return entries.append(']').toString();
    }

    @SuppressWarnings("unchecked")
    private static void clearCacheEntry(String key) throws Exception {
        Field cacheField = ConfigurationProperties.class.getDeclaredField("propertyCache");
        cacheField.setAccessible(true);
        Object cache = cacheField.get(null);
        if (cache instanceof Map) {
            ((Map<String, String>) cache).remove(key);
        }
    }

    @SuppressWarnings("unchecked")
    private static void clearProgrammaticallySetKey(String key) throws Exception {
        Field keysField = ConfigurationProperties.class.getDeclaredField("programmaticallySetKeys");
        keysField.setAccessible(true);
        Object keys = keysField.get(null);
        if (keys instanceof Set) {
            ((Set<String>) keys).remove(key);
        }
    }
}
