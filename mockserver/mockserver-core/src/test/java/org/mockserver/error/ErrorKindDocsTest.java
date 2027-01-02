package org.mockserver.error;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * Every {@link ErrorKind} links to an anchor of its own name on the consumer errors page, and the page documents no
 * kind that does not exist, so a {@code docs} link in an error always lands on its explanation; and the REST spec's
 * {@code Error.kind} lists exactly the kinds, in order, so no error answers a kind the spec does not document.
 */
public class ErrorKindDocsTest {

    private static final Path ERRORS_PAGE = Paths.get("../../jekyll-www.mock-server.com/mock_server/errors.html");
    private static final Path SPEC = Paths.get("src/main/resources/org/mockserver/openapi/mock-server-openapi-embedded-model.yaml");
    private static final Pattern KIND_ANCHOR = Pattern.compile("<a id=\"([A-Z][A-Z0-9_]*)\" class=\"anchor\"");

    @Test
    public void shouldHaveAnAnchorForEveryKindAndNoOther() throws Exception {
        String page = new String(Files.readAllBytes(ERRORS_PAGE), StandardCharsets.UTF_8);
        Set<String> anchors = new TreeSet<>();
        Matcher matcher = KIND_ANCHOR.matcher(page);
        while (matcher.find()) {
            anchors.add(matcher.group(1));
        }
        Set<String> kinds = Arrays.stream(ErrorKind.values()).map(Enum::name).collect(Collectors.toCollection(TreeSet::new));

        assertThat("kinds and their anchors on " + ERRORS_PAGE, anchors, is(kinds));
    }

    @Test
    public void shouldLinkEachKindToItsAnchor() {
        for (ErrorKind kind : ErrorKind.values()) {
            assertThat(kind.docs(), is("https://www.mock-server.com/mock_server/errors.html#" + kind.name()));
        }
    }

    @Test
    public void shouldListEveryKindInTheSpec() throws Exception {
        JsonNode kindEnum = new ObjectMapper(new YAMLFactory()).readTree(Files.readAllBytes(SPEC)).at("/components/schemas/Error/properties/kind/enum");
        List<String> documented = new ArrayList<>();
        kindEnum.forEach(kind -> documented.add(kind.asText()));

        assertThat("Error.kind in " + SPEC, documented, is(Arrays.stream(ErrorKind.values()).map(Enum::name).collect(Collectors.toList())));
    }
}
