package org.mockserver.model;

import org.junit.Test;
import org.mockserver.templates.engine.TemplateSyntaxProblem;

import java.util.regex.PatternSyntaxException;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.core.Is.is;
import static org.mockserver.model.NottableString.string;

public class NottableStringRegexProblemTest {

    @Test
    public void shouldReportAValueThatDoesNotCompileEveryTimeAndNeverMatchItAsARegex() {
        NottableString invalid = string("/a([");

        PatternSyntaxException first = invalid.regexProblem();

        assertThat(first, notNullValue());
        assertThat(first.getDescription(), is("Unclosed character class"));
        assertThat(invalid.matches("/a(["), is(false));
        assertThat(invalid.matches("/a(["), is(false));
        assertThat("still reported once a request has been matched", invalid.regexProblem(), notNullValue());
        assertThat("case-sensitive matching keeps its own result", invalid.matches("/a([", true), is(false));
    }

    @Test
    public void shouldKeepAValueThatCompilesSoMatchingUsesIt() {
        NottableString valid = string("/users/[0-9]+");

        assertThat(valid.regexProblem(), nullValue());
        assertThat(valid.matches("/users/12"), is(true));
        assertThat(valid.matches("/USERS/12"), is(true));
        assertThat(valid.matches("/users/x"), is(false));
        assertThat(valid.regexProblem(), nullValue());
    }

    @Test
    public void shouldNotReportANullValue() {
        assertThat(string(null).regexProblem(), nullValue());
    }

    @Test
    public void shouldReadALineAndColumnFromAnEngineMessageWithoutTheRestOfIt() {
        assertThat(TemplateSyntaxProblem.fromMessage("Lexical error at line 3, column 17.  Encountered: <EOF>").where(), is(" at line 3, column 17"));
        assertThat(TemplateSyntaxProblem.fromMessage("Section close tag with no open tag 'x' @ line 2").where(), is(" at line 2"));
        assertThat(TemplateSyntaxProblem.fromMessage("no location").where(), is(""));
        assertThat(TemplateSyntaxProblem.fromMessage(null).where(), is(""));
    }
}
