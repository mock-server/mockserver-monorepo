package org.mockserver.fixture;

import org.mockserver.file.FileReader;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Limits how much of the files named by {@link org.mockserver.model.FileBody} bodies a {@link FixtureRedactor} reads:
 * each file at most {@code maxFileBytes}, and all of them together at most {@code maxTotalBytes}. Create one for each
 * unit of work, such as one import, because the total is never replenished. Not thread safe.
 */
public final class BodyFileReadBudget {

    private final long maxFileBytes;
    private final long maxTotalBytes;
    private long remainingBytes;
    private final List<String> refusals = new ArrayList<>();

    /**
     * @param maxFileBytes  the most bytes read from one file; values below 1 are read as 1
     * @param maxTotalBytes the most bytes read from all files together; values below 1 are read as 1
     */
    public BodyFileReadBudget(long maxFileBytes, long maxTotalBytes) {
        this.maxFileBytes = Math.max(1, maxFileBytes);
        this.maxTotalBytes = Math.max(1, maxTotalBytes);
        this.remainingBytes = this.maxTotalBytes;
    }

    /**
     * The file's text, read as {@link FileReader#readFileFromClassPathOrPath} reads it, or {@code null} when the file
     * is larger than the per-file limit or than what is left of the total, or is not a regular file (a FIFO or device
     * could block or never end). A missing or unreadable file gives {@code ""}, as {@link org.mockserver.model.FileBody#toString()} does.
     */
    String read(String filePath) {
        boolean limitedByFile = maxFileBytes <= remainingBytes;
        // the largest array a JVM allocates is a few bytes short of Integer.MAX_VALUE
        long limit = Math.min(limitedByFile ? maxFileBytes : remainingBytes, Integer.MAX_VALUE - 16);
        byte[] bytes;
        try (InputStream inputStream = open(filePath)) {
            if (inputStream == null) {
                return null;
            }
            // one byte past the limit shows the file is larger, without reading the rest of it
            bytes = inputStream.readNBytes((int) limit + 1);
        } catch (Exception unreadable) {
            return "";
        }
        remainingBytes -= Math.min(bytes.length, remainingBytes);
        if (bytes.length > limit) {
            refusals.add(limitedByFile
                ? "a body file is larger than the " + maxFileBytes + "-byte limit for checking a file for secret fields"
                : "reading the body file would take this import past its " + maxTotalBytes + "-byte allowance for reading body files to check them for secret fields");
            return null;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * As {@link FileReader#openStreamToFileFromClassPathOrPath}, but null (with a refusal) for a path that exists and is
     * not a regular file.
     */
    private InputStream open(String filePath) throws IOException {
        InputStream resource = FileReader.class.getClassLoader().getResourceAsStream(filePath);
        if (resource != null) {
            return resource;
        }
        File file = new File(filePath).getCanonicalFile();
        if (file.exists() && !Files.isRegularFile(file.toPath())) {
            refusals.add("a body file is not a regular file, so it cannot be checked for secret fields");
            return null;
        }
        return new FileInputStream(file);
    }

    /**
     * The reason for each file refused since the last call, removed from the budget.
     */
    public List<String> drainRefusals() {
        List<String> drained = new ArrayList<>(refusals);
        refusals.clear();
        return drained;
    }
}
