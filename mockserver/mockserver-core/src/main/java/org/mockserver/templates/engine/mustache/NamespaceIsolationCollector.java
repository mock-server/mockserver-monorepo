package org.mockserver.templates.engine.mustache;

import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.MustacheException;
import com.samskivert.mustache.Template;
import org.mockserver.model.X509Certificate;
import org.mockserver.templates.engine.TemplateFunctions;
import org.mockserver.templates.engine.helpers.CryptoTemplateHelper;
import org.mockserver.templates.engine.helpers.CsvTemplateHelper;
import org.mockserver.templates.engine.helpers.HtmlTemplateHelper;
import org.mockserver.templates.engine.helpers.JsonTemplateHelper;
import org.mockserver.templates.engine.helpers.JwtTemplateHelper;
import org.mockserver.templates.engine.helpers.MathTemplateHelper;
import org.mockserver.templates.engine.helpers.RegexTemplateHelper;
import org.mockserver.templates.engine.helpers.StringTemplateHelper;
import org.mockserver.templates.engine.helpers.TemplateFaker;
import org.mockserver.templates.engine.helpers.YamlTemplateHelper;
import org.mockserver.load.IterationContext;
import org.mockserver.templates.engine.model.HttpRequestTemplateObject;
import org.mockserver.templates.engine.model.HttpResponseTemplateObject;
import org.mockserver.templates.engine.model.MultipartPartTemplateObject;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Collection;
import java.util.Date;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The collector every Mustache template renders with while {@code controlPlaneNamespaceMapping} is set.
 * <p>
 * jmustache reads any field or zero-argument method, private and static ones included, of whatever object a template
 * holds. From the request it would reach the logger, then the server state: every namespace's expectations, logs and
 * scenario states, and the configuration. This collector keeps a template to a closed set of types: a name is looked
 * up only on an object of an allowed type, and a value is returned, or iterated, only when it is of an allowed type
 * or a lambda. Every other value fails the render. A lambda is run, but no name is found on it, as its fields hold
 * what it captured.
 */
final class NamespaceIsolationCollector extends ExtendedCollector {

    private static final Set<Class<?>> ALLOWED = Set.of(
        String.class, Boolean.class, Character.class,
        Integer.class, Long.class, Short.class, Byte.class, Double.class, Float.class, BigDecimal.class, BigInteger.class,
        UUID.class,
        HttpRequestTemplateObject.class, HttpResponseTemplateObject.class, MultipartPartTemplateObject.class, X509Certificate.class,
        IterationContext.class,
        TemplateFunctions.class,
        JwtTemplateHelper.class, StringTemplateHelper.class, JsonTemplateHelper.class, MathTemplateHelper.class,
        CryptoTemplateHelper.class, RegexTemplateHelper.class, HtmlTemplateHelper.class, CsvTemplateHelper.class,
        YamlTemplateHelper.class, TemplateFaker.class,
        MustacheDateTemplateHelper.class, MustacheXPathTemplateHelper.class, MustacheListTemplateHelper.class
    );
    // the faker's providers, such as faker.name; its services (FakeValuesService, RandomService) stay out
    private static final String FAKER_PROVIDERS = "net.datafaker.providers.";

    @Override
    public Mustache.VariableFetcher createFetcher(Object ctx, String name) {
        if (!allowedContext(ctx)) {
            // in practice a lambda a section iterates over: no name is found on it, so its captured fields stay hidden
            return null;
        }
        Mustache.VariableFetcher fetcher = super.createFetcher(ctx, name);
        if (fetcher == null) {
            return null;
        }
        return (context, variable) -> {
            Object value = fetcher.get(context, variable);
            if (value == Template.NO_FETCHER_FOUND || allowedValue(value)) {
                return value;
            }
            throw refused(value);
        };
    }

    @Override
    public Iterator<?> toIterator(Object value) {
        Iterator<?> iterator = super.toIterator(value);
        if (iterator == null) {
            return null;
        }
        return new Iterator<Object>() {
            @Override
            public boolean hasNext() {
                return iterator.hasNext();
            }

            @Override
            public Object next() {
                Object element = iterator.next();
                if (allowedValue(element)) {
                    return element;
                }
                throw refused(element);
            }
        };
    }

    static boolean allowedValue(Object value) {
        return value == null || value instanceof Mustache.Lambda || allowedContext(value);
    }

    private static boolean allowedContext(Object ctx) {
        if (ctx == null) {
            return false;
        }
        Class<?> type = ctx.getClass();
        return ALLOWED.contains(type)
            // a map is only ever looked up by key, never by field, and each value it gives is checked
            || ctx instanceof Map || ctx instanceof Map.Entry || ctx instanceof Collection
            || type.isArray()
            || ctx instanceof Date
            || type.getName().startsWith("java.time.")
            || type.getName().startsWith(FAKER_PROVIDERS);
    }

    private static MustacheException refused(Object value) {
        return new MustacheException("a " + (value == null ? "null" : value.getClass().getName()) + " is not available to templates while controlPlaneNamespaceMapping is set");
    }
}
