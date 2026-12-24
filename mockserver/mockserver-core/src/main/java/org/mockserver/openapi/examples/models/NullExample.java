package org.mockserver.openapi.examples.models;

/**
 * A JSON {@code null} inside an object or array example, such as one taken from an enum member
 * or an author example. JSON serialises it as {@code null}; {@link #asString()} keeps the text
 * {@code "null"} that XML and other text renderings gave it before.
 */
public class NullExample extends AbstractExample {

    public NullExample() {
        super.setTypeName("null");
    }

    public String asString() {
        return "null";
    }
}
