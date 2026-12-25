package org.mockserver.serialization.deserializers.body;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reads a JSON array out of the {@code Map} a body deserializer builds. The configured ObjectMapper enables
 * {@code USE_JAVA_ARRAY_FOR_JSON_ARRAY}, so a nested array arrives as {@code Object[]}, not as a {@code List}.
 */
final class BodyFieldArrays {

    private BodyFieldArrays() {
    }

    /**
     * @return the array's elements, or {@code null} if the value is not an array
     */
    static List<?> asList(Object value) {
        if (value instanceof Object[]) {
            return Arrays.asList((Object[]) value);
        } else if (value instanceof List) {
            return (List<?>) value;
        }
        return null;
    }

    /**
     * @return the array's elements if every one is a string, as a GraphQL body's {@code fields} is; otherwise
     * {@code null}, as for a multipart body's {@code fields}, which is an object or an array of objects
     */
    static List<String> asStringList(Object value) {
        List<?> elements = asList(value);
        if (elements == null) {
            return null;
        }
        List<String> strings = new ArrayList<>(elements.size());
        for (Object element : elements) {
            if (!(element instanceof String)) {
                return null;
            }
            strings.add((String) element);
        }
        return strings;
    }
}
