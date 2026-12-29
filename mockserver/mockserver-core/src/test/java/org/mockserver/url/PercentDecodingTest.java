package org.mockserver.url;

import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

public class PercentDecodingTest {

    @Test
    public void shouldDecodeEscapesAsUtf8AndKeepPlus() {
        assertThat(PercentDecoding.decode("a+b%20c"), is("a+b c"));
        assertThat(PercentDecoding.decode("a%2Cb%2fc"), is("a,b/c"));
        assertThat(PercentDecoding.decode("é%C3%A9"), is("éé"));
        assertThat(PercentDecoding.decode("😀%20"), is("😀 "));
        assertThat(PercentDecoding.decode("%F0%9F%98%80"), is("😀"));
    }

    @Test
    public void shouldReturnAValueWithoutEscapesAsItIs() {
        assertThat(PercentDecoding.decode("plain"), is("plain"));
        assertThat(PercentDecoding.decode(""), is(""));
        assertThat(PercentDecoding.decode(null), is(nullValue()));
    }

    @Test
    public void shouldKeepAValueItCannotDecode() {
        assertThat(PercentDecoding.decode("50%"), is("50%"));
        assertThat(PercentDecoding.decode("%4"), is("%4"));
        assertThat(PercentDecoding.decode("%zz"), is("%zz"));
        assertThat(PercentDecoding.decode("%FF"), is("%FF"));
        assertThat(PercentDecoding.decode("%ED%A0%80"), is("%ED%A0%80"));
        // full-width and Arabic-Indic digits are digits to Character.digit, but not hex digits
        assertThat(PercentDecoding.decode("%２３"), is("%２３"));
        assertThat(PercentDecoding.decode("%٢٣"), is("%٢٣"));
        assertThat(PercentDecoding.decode("%20\uD800"), is("%20\uD800"));
        assertThat(PercentDecoding.decode("\uDC00%20"), is("\uDC00%20"));
    }

    @Test
    public void shouldReadOnlyAsciiHexDigits() {
        assertThat(PercentDecoding.hexDigit('0'), is(0));
        assertThat(PercentDecoding.hexDigit('9'), is(9));
        assertThat(PercentDecoding.hexDigit('a'), is(10));
        assertThat(PercentDecoding.hexDigit('F'), is(15));
        assertThat(PercentDecoding.hexDigit('g'), is(-1));
        assertThat(PercentDecoding.hexDigit('１'), is(-1));
    }
}
