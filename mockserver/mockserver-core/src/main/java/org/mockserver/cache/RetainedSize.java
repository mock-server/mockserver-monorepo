package org.mockserver.cache;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Estimates the heap an object graph holds, to weigh a cache entry by what it keeps rather than by what it was built
 * from. Each object reachable from the roots is counted once, at the size a 64-bit JVM with compressed references gives
 * it. Strings, boxed values, arrays, collections and maps are counted from their contents; an object of one of the
 * {@link #WALKED_PACKAGES} from its fields. Any other object, such as a logger or a JDK object, is counted at a fixed
 * size and not looked inside, as it is usually shared rather than held by the entry alone.
 */
public final class RetainedSize {

    /**
     * The packages of the parsed models a cache keeps: swagger-parser's, Jackson 2's and 3's trees, networknt's
     * compiled schemas, MockServer's own. Named from classes, so they stay right when a jar relocates them.
     */
    static final List<String> WALKED_PACKAGES = List.of(
        packageAbove(io.swagger.v3.oas.models.OpenAPI.class, 3),
        packageAbove(com.fasterxml.jackson.databind.node.JsonNodeFactory.class, 0),
        packageAbove(tools.jackson.databind.node.JsonNodeFactory.class, 0),
        packageAbove(com.networknt.schema.Schema.class, 0),
        "org.mockserver.openapi."
    );
    private static final long HEADER = 12;
    private static final long REFERENCE = 4;
    private static final long OPAQUE_OBJECT = 24;
    private static final long MAP = 56;
    private static final long MAP_ENTRY = 40;
    private static final long COLLECTION = 24;
    private static final long SET = MAP + 16;
    private static final ClassValue<Field[]> REFERENCE_FIELDS = new ClassValue<>() {
        @Override
        protected Field[] computeValue(Class<?> type) {
            List<Field> fields = new ArrayList<>();
            for (Class<?> declaring = type; declaring != null && declaring != Object.class; declaring = declaring.getSuperclass()) {
                for (Field field : declaring.getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive() && walked(declaring)) {
                        try {
                            field.setAccessible(true);
                            fields.add(field);
                        } catch (RuntimeException inaccessible) {
                            // counted by its size alone
                        }
                    }
                }
            }
            return fields.toArray(new Field[0]);
        }
    };
    private static final ClassValue<Long> SHALLOW_SIZE = new ClassValue<>() {
        @Override
        protected Long computeValue(Class<?> type) {
            long size = HEADER;
            for (Class<?> declaring = type; declaring != null && declaring != Object.class; declaring = declaring.getSuperclass()) {
                for (Field field : declaring.getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers())) {
                        size += fieldSize(field.getType());
                    }
                }
            }
            return align(size);
        }
    };

    private RetainedSize() {
    }

    /**
     * @param cap stop counting once past this many bytes
     * @return the bytes the roots hold, or a count past {@code cap} once it passes it
     */
    public static long estimate(long cap, Object... roots) {
        IdentityHashMap<Object, Boolean> counted = new IdentityHashMap<>();
        ArrayDeque<Object> pending = new ArrayDeque<>();
        for (Object root : roots) {
            push(pending, root);
        }
        long total = 0;
        while (!pending.isEmpty() && total <= cap) {
            Object value = pending.pop();
            if (counted.put(value, Boolean.TRUE) == null) {
                total += count(value, pending);
            }
        }
        return total;
    }

    private static long count(Object value, ArrayDeque<Object> pending) {
        Class<?> type = value.getClass();
        if (value instanceof String string) {
            // a String and its byte array, one byte a character for Latin-1 text and two for any other
            return align(HEADER + 12) + align(16 + (long) string.length() * (latin1(string) ? 1 : 2));
        }
        if (type.isEnum() || value instanceof Class<?> || value instanceof Boolean) {
            return 0;
        }
        if (value instanceof Number || value instanceof Character) {
            return OPAQUE_OBJECT;
        }
        try {
            if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    push(pending, entry.getKey());
                    push(pending, entry.getValue());
                }
                return MAP + table(map.size()) + MAP_ENTRY * map.size();
            }
            if (value instanceof Collection<?> collection) {
                for (Object element : collection) {
                    push(pending, element);
                }
                return value instanceof Set<?> ? SET + table(collection.size()) + MAP_ENTRY * collection.size() : COLLECTION + align(16 + REFERENCE * (collection.size() + collection.size() / 2));
            }
        } catch (RuntimeException changedWhileCounted) {
            return OPAQUE_OBJECT;
        }
        if (type.isArray()) {
            int length = Array.getLength(value);
            if (value instanceof Object[] elements) {
                for (Object element : elements) {
                    push(pending, element);
                }
                return align(16 + REFERENCE * length);
            }
            return align(16 + fieldSize(type.getComponentType()) * length);
        }
        if (!walked(type)) {
            return OPAQUE_OBJECT;
        }
        for (Field field : REFERENCE_FIELDS.get(type)) {
            try {
                push(pending, field.get(value));
            } catch (IllegalAccessException | RuntimeException unreadable) {
                // counted by its size alone
            }
        }
        return SHALLOW_SIZE.get(type);
    }

    /**
     * @return the package of {@code type} without its last {@code levels} names, ending in a dot
     */
    static String packageAbove(Class<?> type, int levels) {
        String name = type.getPackageName();
        for (int level = 0; level < levels; level++) {
            name = name.substring(0, name.lastIndexOf('.'));
        }
        return name + ".";
    }

    private static boolean walked(Class<?> type) {
        if (type.isRecord()) {
            return true;
        }
        String name = type.getName();
        for (String walkedPackage : WALKED_PACKAGES) {
            if (name.startsWith(walkedPackage)) {
                return true;
            }
        }
        return false;
    }

    private static boolean latin1(String string) {
        for (int index = 0; index < string.length(); index++) {
            if (string.charAt(index) > 0xFF) {
                return false;
            }
        }
        return true;
    }

    private static long table(int entries) {
        // a hash table's array, at its default load factor
        return align(16 + REFERENCE * Math.max(16, Integer.highestOneBit(Math.max(1, entries * 4 / 3)) * 2L));
    }

    private static long fieldSize(Class<?> type) {
        if (type == long.class || type == double.class) {
            return 8;
        }
        if (type == int.class || type == float.class) {
            return 4;
        }
        if (type == short.class || type == char.class) {
            return 2;
        }
        if (type == byte.class || type == boolean.class) {
            return 1;
        }
        return REFERENCE;
    }

    private static long align(long size) {
        return (size + 7) & ~7L;
    }

    private static void push(ArrayDeque<Object> pending, Object value) {
        if (value != null) {
            pending.push(value);
        }
    }
}
