package org.mockserver.codec;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

public class UrlEncodedFormBodyTest {

    private static String formBodyWithParameters(int count) {
        StringBuilder body = new StringBuilder("p0=0");
        for (int i = 1; i < count; i++) {
            body.append("&p").append(i).append("=").append(i);
        }
        return body.toString();
    }

    @Test
    public void shouldSplitIntoTheNonEmptyPairsInOrder() {
        for (String body : new String[]{"", "a", "a=1", "a=1&b=2", "&a=1&&b=2&", "&&", "=&a="}) {
            List<String> expected = new ArrayList<>();
            for (String pair : body.split("&")) {
                if (!pair.isEmpty()) {
                    expected.add(pair);
                }
            }
            assertThat(body, UrlEncodedFormBody.pairs(body), is(expected));
        }
        assertThat(UrlEncodedFormBody.pairs(null), is(List.of()));
    }

    @Test
    public void shouldReadABodyWithAsManyParametersAsTheLimit() {
        assertThat(UrlEncodedFormBody.pairs(formBodyWithParameters(UrlEncodedFormBody.MAX_PARAMETERS)).size(), is(UrlEncodedFormBody.MAX_PARAMETERS));
        assertThat(UrlEncodedFormBody.decode(formBodyWithParameters(UrlEncodedFormBody.MAX_PARAMETERS)).size(), is(UrlEncodedFormBody.MAX_PARAMETERS));
    }

    @Test
    public void shouldNotReadABodyWithMoreParametersThanTheLimit() {
        assertThat(UrlEncodedFormBody.pairs(formBodyWithParameters(UrlEncodedFormBody.MAX_PARAMETERS + 1)), is(nullValue()));
        assertThat(UrlEncodedFormBody.decode(formBodyWithParameters(UrlEncodedFormBody.MAX_PARAMETERS + 1)), is(nullValue()));
    }

    @Test
    public void shouldDecodeLaterValuesOverEarlierOnes() {
        Map<String, String> form = UrlEncodedFormBody.decode("a=1&b&a=%20two&c%3Dd=e%26f");

        assertThat(form.get("a"), is(" two"));
        assertThat(form.get("b"), is(""));
        assertThat(form.get("c=d"), is("e&f"));
        assertThat(form.keySet().containsAll(Arrays.asList("a", "b", "c=d")), is(true));
        assertThat(form.size(), is(3));
    }
}
