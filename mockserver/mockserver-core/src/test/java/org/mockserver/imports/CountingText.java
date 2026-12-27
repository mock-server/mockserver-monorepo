package org.mockserver.imports;

/**
 * A text that counts the characters read from it and fails once more than a bound are read, so a scan that reads a
 * text many times over fails quickly instead of running for minutes.
 */
final class CountingText implements CharSequence {
    private final String text;
    private final long maxReads;
    long reads;

    CountingText(String text, long maxReads) {
        this.text = text;
        this.maxReads = maxReads;
    }

    @Override
    public int length() {
        return text.length();
    }

    @Override
    public char charAt(int index) {
        if (++reads > maxReads) {
            throw new AssertionError("read more than " + maxReads + " characters of a " + text.length() + " character text starting '"
                + text.substring(0, Math.min(40, text.length())) + "'");
        }
        return text.charAt(index);
    }

    @Override
    public CharSequence subSequence(int start, int end) {
        reads += end - start;
        return text.substring(start, end);
    }

    @Override
    public String toString() {
        return text;
    }
}
