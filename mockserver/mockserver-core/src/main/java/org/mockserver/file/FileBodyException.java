package org.mockserver.file;

/**
 * Thrown when the file referenced by a {@code FileBody} cannot be read while materialising a response
 * (or request-matching) body. Carries the offending file path for server-side logging; callers in the
 * response pipeline turn it into a clean, logged 500 whose body does NOT leak the path.
 *
 * @author jamesdbloom
 */
public class FileBodyException extends RuntimeException {

    private final String filePath;
    private final boolean unreadable;

    public FileBodyException(String filePath, Throwable cause) {
        this(filePath, cause, false);
    }

    private FileBodyException(String filePath, Throwable cause, boolean unreadable) {
        super("Exception while loading file body \"" + filePath + "\"", cause);
        this.filePath = filePath;
        this.unreadable = unreadable;
    }

    /**
     * The file at a path the body names as it is, with no check that could refuse it, could not be read.
     */
    public static FileBodyException unreadable(String filePath, Throwable cause) {
        return new FileBodyException(filePath, cause, true);
    }

    public String getFilePath() {
        return filePath;
    }

    /**
     * @return whether this is {@link #unreadable}, rather than a failure of a path that was checked before it was read
     */
    public boolean isUnreadable() {
        return unreadable;
    }
}
