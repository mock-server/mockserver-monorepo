package org.mockserver.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.Completion;
import org.mockserver.model.CompletionGeneration;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.util.Random;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.mockserver.model.Completion.completion;
import static org.mockserver.model.CompletionGeneration.generation;
import static org.mockserver.model.LogNormal.logNormal;

public class StructuredOutputTemplateTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static String answerSchema(String answerConstraints) {
        return "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"" + answerConstraints + "}},"
            + "\"required\":[\"answer\"],\"additionalProperties\":false}";
    }

    /** Generates for {@code seed} and asserts the text matches {@code schema}; returns the "answer" field. */
    private static String generateValidAnswer(String schema, CompletionGeneration generation, long seed) throws Exception {
        Completion generated = LlmCompletionGenerator.generate(
            completion().withOutputSchema(schema), generation, 10, seed, false);
        String text = generated.getText();
        assertThat(text, new JsonSchemaValidator(new MockServerLogger(), schema).isValid(text, false), is(""));
        assertThat(generated.getUsage().getOutputTokens(), is(TokenCounter.estimateTokens(text)));
        return MAPPER.readTree(text).get("answer").asText();
    }

    private static CompletionGeneration fixedLength(double median) {
        return generation().withOutputTokens(logNormal().withMedian(median).withSigma(0.0));
    }

    @Test
    public void shouldKeepTextWithinMaxLengthWhenSampledLengthIsLonger() throws Exception {
        String schema = answerSchema(",\"maxLength\":1000");

        String answer = generateValidAnswer(schema, fixedLength(500), 1L);

        // 500 words would be about 2,400 characters: the field is cut to its maxLength instead
        assertThat(answer.length(), lessThanOrEqualTo(1000));
        assertThat(answer.length(), greaterThanOrEqualTo(990));
    }

    @Test
    public void shouldExtendTextToMinLengthWhenSampledLengthIsShorter() throws Exception {
        String answer = generateValidAnswer(answerSchema(",\"minLength\":200"), fixedLength(5), 1L);

        assertThat(answer.length(), greaterThanOrEqualTo(200));
    }

    @Test
    public void shouldAcceptMinLengthAboveTheOldFixedProbeLength() throws Exception {
        String schema = answerSchema(",\"minLength\":1000");

        assertThat(LlmCompletionGenerator.supportsOutputSchema(schema), is(true));
        assertThat(generateValidAnswer(schema, fixedLength(500), 1L).length(), greaterThanOrEqualTo(1000));
    }

    @Test
    public void shouldHitAnExactLengthWhenMinEqualsMax() throws Exception {
        String schema = answerSchema(",\"minLength\":137,\"maxLength\":137");

        assertThat(generateValidAnswer(schema, fixedLength(3), 1L).length(), is(137));
        assertThat(generateValidAnswer(schema, fixedLength(3000), 2L).length(), is(137));
    }

    @Test
    public void shouldStayWithinRangeAcrossAWideDistribution() throws Exception {
        String schema = answerSchema(",\"minLength\":200,\"maxLength\":1000");
        CompletionGeneration generation = generation().withOutputTokens(logNormal().withMedian(100.0).withSigma(1.5));

        for (long seed = 0; seed < 50; seed++) {
            String answer = generateValidAnswer(schema, generation, seed);
            assertThat(answer.length(), greaterThanOrEqualTo(200));
            assertThat(answer.length(), lessThanOrEqualTo(1000));
        }
    }

    @Test
    public void shouldPadTheFieldThatAcceptsTheLongestText() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{"
            + "\"title\":{\"type\":\"string\",\"maxLength\":20},"
            + "\"answer\":{\"type\":\"string\"}},"
            + "\"required\":[\"title\",\"answer\"],\"additionalProperties\":false}";

        Completion generated = LlmCompletionGenerator.generate(
            completion().withOutputSchema(schema), fixedLength(300), 10, 1L, false);

        assertThat(MAPPER.readTree(generated.getText()).get("answer").asText().split(" ").length,
            greaterThanOrEqualTo(250));
    }

    @Test
    public void shouldHonourASmallMaxLengthWhenItIsTheOnlyStringField() {
        String schema = "{\"type\":\"string\",\"maxLength\":3}";

        Completion generated = LlmCompletionGenerator.generate(
            completion().withOutputSchema(schema), fixedLength(50), 10, 1L, false);

        assertThat(new JsonSchemaValidator(new MockServerLogger(), schema).isValid(generated.getText(), false), is(""));
    }

    @Test
    public void shouldNotTreatAnEnumThatMatchesOneProbeAsFreeText() {
        // a single 1-character probe can be "a"; filler of that length need not be
        assertThat(LlmCompletionGenerator.supportsOutputSchema("{\"type\":\"string\",\"enum\":[\"a\"]}"), is(false));
    }

    @Test
    public void shouldCutFillerAtAWordBoundaryWhenThatStaysInRange() {
        String text = StructuredOutputTemplate.fillerWithin(500, 10, 40, new Random(3));

        assertThat(text.length(), lessThanOrEqualTo(40));
        assertThat(text.length(), greaterThanOrEqualTo(10));
        assertThat(text.endsWith(" "), is(false));
    }
}
