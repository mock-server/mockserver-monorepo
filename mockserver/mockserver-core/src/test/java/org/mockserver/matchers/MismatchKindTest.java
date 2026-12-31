package org.mockserver.matchers;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

public class MismatchKindTest {

    // the literal format a call records a difference with, up to its first argument; a call passing no literal is skipped
    private static final Pattern DIFFERENCE_FORMAT = Pattern.compile("\\.(?:addDifference|addSchemaFailure|addSchemaUndecided|addSchemaDifference|addValidationFailure)\\([^\"();]*?\"([^\"{]*)");
    // CaughtMatchFailure builds its format from the kind each matcher passes it
    private static final Pattern UNDECIDED_KIND = Pattern.compile("CaughtMatchFailure\\.undecided\\([^\"();]*?\"([^\"]+)\"");
    private static final String UNDECIDED_FORMAT = " match undecided expected:";

    @Test
    public void shouldNameTheKindOfASchemaFailure() {
        assertThat(MismatchKind.of(List.of("json schema match failed because: x schema: y")), is("json schema mismatch"));
        assertThat(MismatchKind.of(List.of("graphql variables schema validation failed expected: x")), is("graphql variables schema mismatch"));
        assertThat(MismatchKind.of(List.of("json-rpc params schema validation failed expected: x")), is("json-rpc params schema mismatch"));
    }

    @Test
    public void shouldNameAnUndecidedMatch() throws IOException {
        List<String> undecided = differenceFormats().stream().filter(format -> format.endsWith(UNDECIDED_FORMAT)).collect(Collectors.toList());
        assertThat("must find every kind of matcher that can be undecided", undecided.size(), greaterThan(4));
        for (String format : undecided) {
            assertThat(format, MismatchKind.of(List.of(format)), is("match undecided"));
        }
    }

    @Test
    public void shouldReadTheLastDifferenceAndIgnoreLeadingWhitespace() {
        assertThat(MismatchKind.of(List.of("string or regex match failed expected: a found: b", "  multimap match failed expected: x")), is("missing or different entry"));
        assertThat(MismatchKind.of(List.of("something else entirely")), is(nullValue()));
        assertThat(MismatchKind.of(List.of()), is(nullValue()));
        assertThat(MismatchKind.of(null), is(nullValue()));
    }

    @Test
    public void shouldNameTheKindOfEveryDifferenceFormatInTheMainSources() throws IOException {
        List<String> formats = differenceFormats();
        assertThat("must find the matchers' difference formats", formats.size(), greaterThan(30));
        List<String> unnamed = formats.stream().filter(format -> MismatchKind.of(List.of(format)) == null).collect(Collectors.toList());
        assertThat("difference formats with no kind in MismatchKind - add a label for each:\n" + String.join("\n", unnamed), unnamed, is(empty()));
    }

    private static List<String> differenceFormats() throws IOException {
        TreeSet<String> formats = new TreeSet<>();
        List<Path> modules;
        try (Stream<Path> list = Files.list(Paths.get(".."))) {
            modules = list.filter(Files::isDirectory).collect(Collectors.toList());
        }
        for (Path module : modules) {
            Path main = module.resolve(Paths.get("src", "main", "java"));
            if (!Files.isDirectory(main)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(main)) {
                for (Path file : files.filter(path -> path.toString().endsWith(".java")).collect(Collectors.toList())) {
                    String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                    Matcher matcher = DIFFERENCE_FORMAT.matcher(source);
                    while (matcher.find()) {
                        if (!matcher.group(1).isBlank() && !matcher.group(1).equals(UNDECIDED_FORMAT)) {
                            formats.add(matcher.group(1));
                        }
                    }
                    Matcher undecided = UNDECIDED_KIND.matcher(source);
                    while (undecided.find()) {
                        formats.add(undecided.group(1) + UNDECIDED_FORMAT);
                    }
                }
            }
        }
        return new ArrayList<>(formats);
    }
}
