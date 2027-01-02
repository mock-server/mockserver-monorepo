package org.mockserver.socket;

import io.netty.channel.unix.Errors;
import org.apache.commons.lang3.exception.ExceptionUtils;

import java.io.IOException;
import java.net.BindException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recognises the operating system refusing to bind a port, whichever transport asked. NIO reports a
 * {@link BindException}; the epoll, kqueue and io_uring transports report Netty's own {@link Errors.NativeIoException}
 * ({@code bind(..) failed with error(-98): Address already in use}), which is not a {@code BindException}. The reason
 * is read from the error number where there is one, else from the operating system's text, on Linux and BSD alike.
 */
public final class BindFailure {

    public enum Reason {
        IN_USE,
        PERMISSION_DENIED,
        ADDRESS_NOT_AVAILABLE,
        OTHER
    }

    private static final Pattern NATIVE_BIND = Pattern.compile("^bind\\(\\.\\.\\) failed(?: with error\\((-?\\d+)\\))?:");

    private BindFailure() {
    }

    /**
     * @return the exception in {@code failure}'s causes that reports a refused bind, or null when there is none
     */
    public static Throwable find(Throwable failure) {
        for (Throwable cause : ExceptionUtils.getThrowableList(failure)) {
            if (cause instanceof BindException || isNativeBind(cause)) {
                return cause;
            }
        }
        return null;
    }

    public static Reason reason(Throwable bindFailure) {
        Integer errno = errno(bindFailure);
        if (errno != null) {
            switch (Math.abs(errno)) {
                case 98: // Linux EADDRINUSE
                case 48: // BSD and macOS EADDRINUSE
                    return Reason.IN_USE;
                case 13: // EACCES
                case 1: // EPERM
                    return Reason.PERMISSION_DENIED;
                case 99: // Linux EADDRNOTAVAIL
                case 49: // BSD and macOS EADDRNOTAVAIL
                    return Reason.ADDRESS_NOT_AVAILABLE;
                default:
                    break;
            }
        }
        String message = String.valueOf(bindFailure == null ? null : bindFailure.getMessage()).toLowerCase();
        if (message.contains("in use")) {
            return Reason.IN_USE;
        }
        if (message.contains("permission denied") || message.contains("not permitted")) {
            return Reason.PERMISSION_DENIED;
        }
        if (message.contains("assign requested address")) {
            return Reason.ADDRESS_NOT_AVAILABLE;
        }
        return Reason.OTHER;
    }

    private static boolean isNativeBind(Throwable cause) {
        return cause instanceof IOException && cause.getMessage() != null && NATIVE_BIND.matcher(cause.getMessage()).find();
    }

    private static Integer errno(Throwable bindFailure) {
        if (bindFailure instanceof Errors.NativeIoException) {
            return ((Errors.NativeIoException) bindFailure).expectedErr();
        }
        if (bindFailure != null && bindFailure.getMessage() != null) {
            Matcher nativeBind = NATIVE_BIND.matcher(bindFailure.getMessage());
            if (nativeBind.find() && nativeBind.group(1) != null) {
                return Integer.parseInt(nativeBind.group(1));
            }
        }
        return null;
    }
}
