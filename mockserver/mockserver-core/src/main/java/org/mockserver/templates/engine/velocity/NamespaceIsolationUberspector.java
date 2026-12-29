package org.mockserver.templates.engine.velocity;

import net.datafaker.providers.base.BaseFaker;
import net.datafaker.service.FakeValuesService;
import net.datafaker.service.FakerContext;
import org.apache.velocity.exception.VelocityException;
import org.apache.velocity.tools.generic.ImportSupport;
import org.apache.velocity.tools.generic.XmlTool;
import org.apache.velocity.util.introspection.Info;
import org.apache.velocity.util.introspection.SecureUberspector;
import org.apache.velocity.util.introspection.VelMethod;
import org.apache.velocity.util.introspection.VelPropertyGet;
import org.apache.velocity.util.introspection.VelPropertySet;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

/**
 * The Velocity sandbox while {@code controlPlaneNamespaceMapping} is set and class loading is disallowed:
 * {@link SecureUberspector}, and also a template may neither call a method on, nor be given, an object that can read a
 * server file or URL, or that changes the faker every template shares. A method call is checked when it is resolved
 * and its result each time it returns, so the check holds however the object was reached.
 */
public class NamespaceIsolationUberspector extends SecureUberspector {

    /**
     * Objects a template may not hold. A DOM node can load a document through DOM Load and Save; the faker's value
     * service and context can load a file or URL and change the shared faker.
     */
    static final List<Class<?>> DENIED_TYPES = List.of(
        org.w3c.dom.Node.class,
        org.w3c.dom.NodeList.class,
        org.w3c.dom.NamedNodeMap.class,
        org.w3c.dom.DOMImplementation.class,
        org.w3c.dom.DOMConfiguration.class,
        org.w3c.dom.ls.DOMImplementationLS.class,
        org.w3c.dom.ls.LSParser.class,
        org.w3c.dom.ls.LSInput.class,
        org.w3c.dom.ls.LSSerializer.class,
        FakeValuesService.class,
        FakerContext.class,
        java.util.Random.class,
        java.io.File.class,
        java.nio.file.Path.class,
        java.nio.file.FileSystem.class,
        java.net.URL.class,
        java.net.URI.class,
        java.net.URLConnection.class,
        java.io.InputStream.class,
        java.io.Reader.class,
        ClassLoader.class
    );

    /**
     * Faker methods that read a file or URL, or evaluate an expression that can call any faker method by name.
     */
    static final Set<String> DENIED_FAKER_METHODS = Set.of("addPath", "addUrl", "expression", "doWith", "getProvider", "populate", "fakeValuesService", "getContext");

    @Override
    public VelMethod getMethod(Object obj, String methodName, Object[] args, Info i) {
        refuseTarget(obj, methodName, i);
        VelMethod method = super.getMethod(obj, methodName, args, i);
        return method == null ? null : new CheckedMethod(method, i);
    }

    @Override
    public VelPropertyGet getPropertyGet(Object obj, String identifier, Info i) {
        refuseTarget(obj, identifier, i);
        VelPropertyGet get = super.getPropertyGet(obj, identifier, i);
        if (get == null) {
            return null;
        }
        if (obj instanceof BaseFaker && DENIED_FAKER_METHODS.contains(get.getMethodName())) {
            throw refused(obj, get.getMethodName(), i);
        }
        return new CheckedPropertyGet(get, i);
    }

    @Override
    public VelPropertySet getPropertySet(Object obj, String identifier, Object arg, Info i) {
        refuseTarget(obj, identifier, i);
        return super.getPropertySet(obj, identifier, arg, i);
    }

    static boolean isDenied(Object value) {
        if (value == null) {
            return false;
        }
        for (Class<?> denied : DENIED_TYPES) {
            if (denied.isInstance(value)) {
                return true;
            }
        }
        // only the isolated tools may read; a plain JSON or XML tool, however a template reached it, may not be used
        return value instanceof XmlTool || (value instanceof ImportSupport && !(value instanceof IsolatedJsonTool));
    }

    private static void refuseTarget(Object obj, String name, Info i) {
        if (isDenied(obj) || (obj instanceof BaseFaker && DENIED_FAKER_METHODS.contains(name))) {
            throw refused(obj, name, i);
        }
    }

    private static VelocityException refused(Object obj, String name, Info i) {
        return new VelocityException("calling " + name + " on " + obj.getClass().getName() + " is not available to templates while controlPlaneNamespaceMapping is set"
            + (i != null ? " at " + i : ""));
    }

    private static Object checkedResult(Object result, String name, Info i) {
        if (isDenied(result)) {
            throw new VelocityException(name + " returned " + result.getClass().getName() + ", which templates may not use while controlPlaneNamespaceMapping is set"
                + (i != null ? " at " + i : ""));
        }
        return result;
    }

    private static final class CheckedMethod implements VelMethod {
        private final VelMethod method;
        private final Info info;

        private CheckedMethod(VelMethod method, Info info) {
            this.method = method;
            this.info = info;
        }

        @Override
        public Object invoke(Object o, Object[] params) throws IllegalAccessException, InvocationTargetException {
            return checkedResult(method.invoke(o, params), method.getMethodName(), info);
        }

        @Override
        public boolean isCacheable() {
            return method.isCacheable();
        }

        @Override
        public String getMethodName() {
            return method.getMethodName();
        }

        @Override
        public Method getMethod() {
            return method.getMethod();
        }

        @Override
        public Class<?> getReturnType() {
            return method.getReturnType();
        }
    }

    private static final class CheckedPropertyGet implements VelPropertyGet {
        private final VelPropertyGet get;
        private final Info info;

        private CheckedPropertyGet(VelPropertyGet get, Info info) {
            this.get = get;
            this.info = info;
        }

        @Override
        public Object invoke(Object o) throws Exception {
            return checkedResult(get.invoke(o), get.getMethodName(), info);
        }

        @Override
        public boolean isCacheable() {
            return get.isCacheable();
        }

        @Override
        public String getMethodName() {
            return get.getMethodName();
        }
    }
}
