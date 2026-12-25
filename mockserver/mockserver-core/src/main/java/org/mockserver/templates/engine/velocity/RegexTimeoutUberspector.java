package org.mockserver.templates.engine.velocity;

import org.apache.velocity.util.introspection.AbstractChainableUberspector;
import org.apache.velocity.util.introspection.Info;
import org.apache.velocity.util.introspection.VelMethod;
import org.mockserver.matchers.MatchingTimeoutExecutor;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Runs every {@link String} method a Velocity template calls whose first parameter is a
 * {@code String}, other than the known literal ones such as {@code indexOf}, under the regex
 * matching timeout, as the {@code $regex} helper does. {@code matches}, {@code replaceAll},
 * {@code replaceFirst}, {@code split} and {@code splitWithDelimiters} are stopped at the timeout: then
 * {@code matches} is {@code false}, a replace returns the string unchanged and a split returns the
 * whole string as its only element. Any other such call, including a method added by a later JDK or
 * an argument that cannot be converted, has its caller released at the timeout with the same results.
 */
public class RegexTimeoutUberspector extends AbstractChainableUberspector {

    /**
     * The engine's application attribute holding the {@link LongSupplier} of the live regex matching timeout.
     */
    public static final String TIMEOUT_ATTRIBUTE = RegexTimeoutUberspector.class.getName() + ".timeoutMillis";

    private static final Set<String> LITERAL_METHODS = new HashSet<>(Arrays.asList(
        "compareTo", "compareToIgnoreCase", "concat", "endsWith", "equalsIgnoreCase", "getBytes",
        "indexOf", "lastIndexOf", "startsWith", "format", "equalsFoldCase", "compareToFoldCase"
    ));

    private static final Set<String> STOPPABLE_REGEX_METHODS = new HashSet<>(Arrays.asList(
        "matches", "replaceAll", "replaceFirst", "split", "splitWithDelimiters"
    ));

    private static final Method PATTERN_SPLIT_WITH_DELIMITERS = patternSplitWithDelimiters();

    // keyed by String's own methods only, so it stays small
    private static final Map<Method, Boolean> TAKES_A_REGEX = new ConcurrentHashMap<>();

    private static boolean takesARegex(Method method) {
        return method.getParameterCount() > 0 && method.getParameterTypes()[0] == String.class && !LITERAL_METHODS.contains(method.getName());
    }

    private static Method patternSplitWithDelimiters() {
        try {
            return Pattern.class.getMethod("splitWithDelimiters", CharSequence.class, int.class);
        } catch (NoSuchMethodException beforeJava21) {
            return null;
        }
    }

    @Override
    public VelMethod getMethod(Object obj, String methodName, Object[] args, Info info) {
        VelMethod method = super.getMethod(obj, methodName, args, info);
        if (!(obj instanceof String) || method == null || method.getMethod() == null || method.getMethod().getDeclaringClass() != String.class) {
            return method;
        }
        if (!TAKES_A_REGEX.computeIfAbsent(method.getMethod(), RegexTimeoutUberspector::takesARegex)) {
            return method;
        }
        Object timeout = rsvc != null ? rsvc.getApplicationAttribute(TIMEOUT_ATTRIBUTE) : null;
        return timeout instanceof LongSupplier ? new TimedRegexMethod(method, (LongSupplier) timeout) : method;
    }

    private static final class TimedRegexMethod implements VelMethod {
        private final VelMethod inner;
        private final LongSupplier timeoutMillis;

        private TimedRegexMethod(VelMethod inner, LongSupplier timeoutMillis) {
            this.inner = inner;
            this.timeoutMillis = timeoutMillis;
        }

        @Override
        public Object invoke(Object o, Object[] params) throws IllegalAccessException, InvocationTargetException {
            long timeout = timeoutMillis.getAsLong();
            String name = inner.getMethodName();
            String description = "template String." + name;
            if (!(o instanceof String) || params == null || params.length == 0 || params[0] == null || !STOPPABLE_REGEX_METHODS.contains(name)) {
                return invokeOutsideMatching(o, params, timeout, description);
            }
            String input = (String) o;
            String regex = String.valueOf(params[0]);
            Pattern pattern;
            try {
                pattern = Pattern.compile(regex);
            } catch (RuntimeException invalid) {
                throw new InvocationTargetException(invalid);
            }
            try {
                switch (name) {
                    case "matches":
                        if (params.length == 1) {
                            return MatchingTimeoutExecutor.applyRegexWithTimeout(timeout, description, pattern, input,
                                text -> pattern.matcher(text).matches(), Boolean.FALSE);
                        }
                        break;
                    case "replaceAll":
                    case "replaceFirst":
                        if (params.length == 2 && params[1] != null) {
                            String replacement = String.valueOf(params[1]);
                            boolean all = "replaceAll".equals(name);
                            return MatchingTimeoutExecutor.applyRegexWithTimeout(timeout, description, pattern, input,
                                text -> all ? pattern.matcher(text).replaceAll(replacement) : pattern.matcher(text).replaceFirst(replacement), input);
                        }
                        break;
                    case "split":
                        if (params.length == 1) {
                            return MatchingTimeoutExecutor.applyRegexWithTimeout(timeout, description, pattern, input,
                                text -> pattern.split(text), new String[]{input});
                        }
                        if (params.length == 2 && params[1] instanceof Number) {
                            int limit = ((Number) params[1]).intValue();
                            return MatchingTimeoutExecutor.applyRegexWithTimeout(timeout, description, pattern, input,
                                text -> pattern.split(text, limit), new String[]{input});
                        }
                        break;
                    case "splitWithDelimiters":
                        if (PATTERN_SPLIT_WITH_DELIMITERS != null && params.length == 2 && params[1] instanceof Number) {
                            int limit = ((Number) params[1]).intValue();
                            return MatchingTimeoutExecutor.applyRegexWithTimeout(timeout, description, pattern, input,
                                text -> splitWithDelimiters(pattern, text, limit), new String[]{input});
                        }
                        break;
                    default:
                        break;
                }
            } catch (RuntimeException thrown) {
                throw new InvocationTargetException(thrown);
            }
            return invokeOutsideMatching(o, params, timeout, description);
        }

        private static String[] splitWithDelimiters(Pattern pattern, CharSequence text, int limit) {
            try {
                return (String[]) PATTERN_SPLIT_WITH_DELIMITERS.invoke(pattern, text, limit);
            } catch (InvocationTargetException thrown) {
                Throwable cause = thrown.getCause();
                if (cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                if (cause instanceof Error) {
                    throw (Error) cause;
                }
                throw new IllegalStateException(cause);
            } catch (IllegalAccessException inaccessible) {
                throw new IllegalStateException(inaccessible);
            }
        }

        private Object invokeOutsideMatching(Object o, Object[] params, long timeout, String description) throws IllegalAccessException, InvocationTargetException {
            String expression = params != null && params.length > 0 ? String.valueOf(params[0]) : "";
            try {
                return MatchingTimeoutExecutor.callOutsideMatchingWithTimeout(timeout, description, expression, () -> {
                    try {
                        return inner.invoke(o, params);
                    } catch (IllegalAccessException | InvocationTargetException thrown) {
                        throw new InvocationFailure(thrown);
                    }
                }, onTimeout(o));
            } catch (InvocationFailure failure) {
                if (failure.getCause() instanceof InvocationTargetException) {
                    throw (InvocationTargetException) failure.getCause();
                }
                throw (IllegalAccessException) failure.getCause();
            } catch (RuntimeException thrown) {
                throw new InvocationTargetException(thrown);
            }
        }

        private Object onTimeout(Object o) {
            Class<?> returnType = inner.getReturnType();
            if (returnType == boolean.class || returnType == Boolean.class) {
                return Boolean.FALSE;
            }
            if (returnType == String.class) {
                return o;
            }
            if (returnType == String[].class) {
                return new String[]{String.valueOf(o)};
            }
            return null;
        }

        @Override
        public boolean isCacheable() {
            return inner.isCacheable();
        }

        @Override
        public String getMethodName() {
            return inner.getMethodName();
        }

        @Override
        public Method getMethod() {
            return inner.getMethod();
        }

        @Override
        public Class<?> getReturnType() {
            return inner.getReturnType();
        }
    }

    private static final class InvocationFailure extends RuntimeException {
        private InvocationFailure(Exception cause) {
            super(cause);
        }
    }
}
