package org.mockserver.openapi.examples;

import com.fasterxml.jackson.databind.ObjectWriter;
import org.junit.Test;
import org.mockserver.openapi.examples.models.ArrayExample;
import org.mockserver.openapi.examples.models.IntegerExample;
import org.mockserver.openapi.examples.models.StringExample;
import org.mockserver.serialization.ObjectMapperFactory;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;

public class BoundedExampleWriterTest {

    private static final ObjectWriter WRITER = ObjectMapperFactory.createObjectMapper(new JsonNodeExampleSerializer()).writer();

    @Test(timeout = 10_000)
    public void shouldWriteJsonOfExactlyTheLimit() throws Exception {
        // "\"abcde\"" is 7 characters
        assertThat(BoundedExampleWriter.writeJson(WRITER, new StringExample("abcde"), 7), is("\"abcde\""));
    }

    @Test(timeout = 10_000)
    public void shouldRejectJsonOneCharacterOverTheLimit() {
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class,
            () -> BoundedExampleWriter.writeJson(WRITER, new StringExample("abcde"), 6));

        assertThat(tooLarge.getMessage(), is("generated example would be too large, its serialised form exceeds the limit of 6 characters"));
        assertThat(tooLarge.isImportTotalExceeded(), is(false));
    }

    @Test(timeout = 10_000)
    public void shouldWriteXmlOfExactlyTheLimitAndRejectOneByteMore() {
        ArrayExample array = new ArrayExample();
        array.setName("items");
        array.add(new IntegerExample(1));
        String xml = new XmlExampleSerializer().serialize(array);

        assertThat(new XmlExampleSerializer(xml.length()).serialize(array), is(xml));
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class,
            () -> new XmlExampleSerializer(xml.length() - 1).serialize(array));
        assertThat(tooLarge.getMessage(), containsString("its serialised XML exceeds the limit of " + (xml.length() - 1) + " bytes"));
    }

    @Test(timeout = 10_000)
    public void shouldChargeEveryKeptExampleToTheImportSerialisedTotal() throws Exception {
        // "\"abcde\"" is 7 characters: one fits a total of 14 twice, a third does not
        GenerationOptions importOptions = GenerationOptions.forImport(null, 100, 100, 14);

        assertThat(BoundedExampleWriter.writeJson(WRITER, new StringExample("abcde"), importOptions), is("\"abcde\""));
        assertThat(BoundedExampleWriter.writeAuthorJson(WRITER, "abcde", importOptions), is("\"abcde\""));
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class,
            () -> BoundedExampleWriter.writeJson(WRITER, new StringExample("abcde"), importOptions));

        assertThat(tooLarge.isImportTotalExceeded(), is(true));
        assertThat(tooLarge.getMessage(), is("generated examples would be too large, together they exceed the limit of 14 serialised characters for one request or initializer file"));
        assertThrows(GeneratedExampleTooLargeException.class, () -> GenerationOptions.keep(importOptions, "x"));
        assertThat(GenerationOptions.keep(null, "anything"), is("anything"));
    }

    @Test(timeout = 10_000)
    public void shouldChargeAKeptXmlDocumentToTheImportSerialisedTotal() {
        ArrayExample array = new ArrayExample();
        array.setName("items");
        array.add(new IntegerExample(1));
        int length = new XmlExampleSerializer().serialize(array).length();
        GenerationOptions importOptions = GenerationOptions.forImport(null, 100, 100, length + 1);

        new XmlExampleSerializer(importOptions).serialize(array);
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> new XmlExampleSerializer(importOptions).serialize(array));
        assertThat(tooLarge.isImportTotalExceeded(), is(true));
    }

    @Test(timeout = 10_000)
    public void shouldAllowFourSerialisedCharactersPerGeneratedCharacter() {
        assertThat(GenerationBudget.maxSerialisedCharacters(GenerationBudget.DEFAULT_MAX_CHARACTERS), is(4_000_000L));
        assertThat(GenerationBudget.maxSerialisedCharacters(Long.MAX_VALUE), is(Long.MAX_VALUE));
    }
}
