package org.mockserver.validator;

import java.util.Objects;

/**
 * One reason a document failed a schema check, or could not be checked, held as fields rather than text so every
 * surface (the 400 response, a match difference, explain, MCP, the dashboard) can render it, or a remediation hint
 * read its {@link Kind}. {@code found} has already been redacted and shortened by its producer; see
 * {@link SchemaProblems}.
 */
public final class SchemaProblem {

    public enum Kind {
        TYPE, REQUIRED, ENUM, CONST, PATTERN, FORMAT, LENGTH, RANGE, ITEMS, NOT_ALLOWED, ONE_OF, ANY_OF, NOT,
        NOT_JSON, NOT_XML, SCHEMA_INVALID, UNDECIDED, OTHER
    }

    public enum SchemaType {
        JSON_SCHEMA, XML_SCHEMA
    }

    private final Kind kind;
    private final SchemaType schemaType;
    private final String keyword;
    private final String location;
    private final String pointer;
    private final String expected;
    private final String found;
    private final String branch;
    private final int branchIndex;
    private final String message;
    private final String hint;

    private SchemaProblem(Builder builder) {
        this.kind = Objects.requireNonNull(builder.kind);
        this.schemaType = builder.schemaType;
        this.keyword = builder.keyword;
        this.location = builder.location;
        this.pointer = builder.pointer;
        this.expected = builder.expected;
        this.found = builder.found;
        this.branch = builder.branch;
        this.branchIndex = builder.branchIndex;
        this.message = Objects.requireNonNull(builder.message);
        this.hint = builder.hint;
    }

    public static Builder problem(Kind kind, String message) {
        return new Builder(kind, message);
    }

    public Kind getKind() {
        return kind;
    }

    public SchemaType getSchemaType() {
        return schemaType;
    }

    /**
     * The schema keyword that failed, such as {@code type} or {@code required}, or null.
     */
    public String getKeyword() {
        return keyword;
    }

    /**
     * Where in the document the problem is, such as {@code $.address.zip}, or null for the whole document.
     */
    public String getLocation() {
        return location;
    }

    /**
     * The same place as a JSON pointer, such as {@code /address/zip}, or null.
     */
    public String getPointer() {
        return pointer;
    }

    public String getExpected() {
        return expected;
    }

    /**
     * What the document holds there, already redacted and shortened, or null.
     */
    public String getFound() {
        return found;
    }

    /**
     * Which alternative of a {@code oneOf} or {@code anyOf} this problem belongs to, such as "alternative 2 of 3".
     */
    public String getBranch() {
        return branch;
    }

    int getBranchIndex() {
        return branchIndex;
    }

    /**
     * What is wrong, without the location or branch.
     */
    public String getMessage() {
        return message;
    }

    /**
     * What to change, or null.
     */
    public String getHint() {
        return hint;
    }

    /**
     * The problem as one line of a report: {@code <location>: <message> (<branch>); <hint>}, leaving out what is null.
     */
    public String line() {
        StringBuilder line = new StringBuilder();
        if (location != null) {
            line.append(location).append(": ");
        }
        line.append(message);
        if (branch != null) {
            line.append(" (").append(branch).append(')');
        }
        if (hint != null) {
            line.append("; ").append(hint);
        }
        return line.toString();
    }

    public Builder toBuilder() {
        Builder builder = new Builder(kind, message);
        builder.schemaType = schemaType;
        builder.keyword = keyword;
        builder.location = location;
        builder.pointer = pointer;
        builder.expected = expected;
        builder.found = found;
        builder.branch = branch;
        builder.branchIndex = branchIndex;
        builder.hint = hint;
        return builder;
    }

    @Override
    public String toString() {
        return line();
    }

    public static final class Builder {
        private Kind kind;
        private SchemaType schemaType = SchemaType.JSON_SCHEMA;
        private String keyword;
        private String location;
        private String pointer;
        private String expected;
        private String found;
        private String branch;
        private int branchIndex = -1;
        private String message;
        private String hint;

        private Builder(Kind kind, String message) {
            this.kind = kind;
            this.message = message;
        }

        public Builder kind(Kind kind) {
            this.kind = kind;
            return this;
        }

        public Builder schemaType(SchemaType schemaType) {
            this.schemaType = schemaType;
            return this;
        }

        public Builder keyword(String keyword) {
            this.keyword = keyword;
            return this;
        }

        public Builder location(String location) {
            this.location = location;
            return this;
        }

        public Builder pointer(String pointer) {
            this.pointer = pointer;
            return this;
        }

        public Builder expected(String expected) {
            this.expected = expected;
            return this;
        }

        public Builder found(String found) {
            this.found = found;
            return this;
        }

        public Builder branch(String branch, int branchIndex) {
            this.branch = branch;
            this.branchIndex = branch == null ? -1 : branchIndex;
            return this;
        }

        public Builder message(String message) {
            this.message = message;
            return this;
        }

        public Builder hint(String hint) {
            this.hint = hint;
            return this;
        }

        public SchemaProblem build() {
            return new SchemaProblem(this);
        }
    }
}
