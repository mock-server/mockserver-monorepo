package org.mockserver.mock;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;
import static org.hamcrest.core.StringStartsWith.startsWith;
import static org.junit.Assert.assertThrows;

public class ScenarioManagerKeyParserTest {

    @Test
    public void shouldRoundTripEveryEncoderWrittenKey() {
        List<String> names = Arrays.asList("", "a", "test", "name:with:colons", ":", "::", "4:x:N", "7:x:V1:y", "ünï©ødé");
        List<String> isolations = Arrays.asList(null, "", "s1", "iso:value", ":", "V0:", "3:abc");
        for (String name : names) {
            for (String isolation : isolations) {
                String encoded = new ScenarioManager.ScenarioKey(name, isolation).toString();
                ScenarioManager.ScenarioKey parsed = ScenarioManager.parseKey(encoded);
                assertThat(encoded, parsed.getScenarioName(), is(name));
                assertThat(encoded, parsed.getIsolation(), is(isolation));
            }
        }
    }

    @Test
    public void shouldRejectNegativeNameLength() {
        assertRejected("-1:test:N", "negative name length");
        assertRejected("-5:test:N", "negative name length");
        assertRejected(Integer.MIN_VALUE + ":test:N", "negative name length");
    }

    @Test
    public void shouldRejectNameLengthThatWouldOverflow() {
        assertRejected(Integer.MAX_VALUE + ":test:N", "name length exceeds key");
        assertRejected((Integer.MAX_VALUE - 1) + ":test:N", "name length exceeds key");
    }

    @Test
    public void shouldRejectNameLengthPastEndOfKey() {
        assertRejected("5:test:N", "missing separator after name");
        assertRejected("6:test:N", "name length exceeds key");
        assertRejected("7:test:N", "name length exceeds key");
        assertRejected("100:test:N", "name length exceeds key");
        assertRejected("4:test", "name length exceeds key");
    }

    @Test
    public void shouldRejectNegativeIsolationLength() {
        assertRejected("4:test:V-1:s1", "negative isolation length");
        assertRejected("4:test:V" + Integer.MIN_VALUE + ":s1", "negative isolation length");
    }

    @Test
    public void shouldRejectIsolationLengthThatWouldOverflow() {
        assertRejected("4:test:V" + Integer.MAX_VALUE + ":s1", "isolation length does not match key");
        assertRejected("4:test:V" + (Integer.MAX_VALUE - 1) + ":", "isolation length does not match key");
    }

    @Test
    public void shouldRejectIsolationLengthPastEndOfKey() {
        assertRejected("4:test:V3:s1", "isolation length does not match key");
        assertRejected("4:test:V1:", "isolation length does not match key");
    }

    @Test
    public void shouldRejectTrailingCharacters() {
        assertRejected("4:test:V1:s1", "isolation length does not match key");
        assertRejected("4:test:Nextra", "trailing characters after flag");
        assertRejected("4:test:N:", "trailing characters after flag");
    }

    @Test
    public void shouldRejectOtherMalformedKeys() {
        assertRejected("", "missing name length");
        assertRejected(":test:N", "missing name length");
        assertRejected("x:test:N", "bad name length");
        assertRejected("99999999999:test:N", "bad name length");
        assertRejected("4:test:", "missing flag");
        assertRejected("4:test:X", "unknown flag");
        assertRejected("4:test:V2", "missing isolation length separator");
        assertRejected("4:test:V:s1", "bad isolation length");
        assertRejected("4:test:Vx:s1", "bad isolation length");
    }

    private static void assertRejected(String key, String reason) {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> ScenarioManager.parseKey(key));
        assertThat(exception.getMessage(), startsWith("invalid scenario key format (" + reason));
    }
}
