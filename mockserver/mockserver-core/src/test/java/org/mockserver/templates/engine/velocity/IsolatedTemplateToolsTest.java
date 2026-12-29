package org.mockserver.templates.engine.velocity;

import net.datafaker.providers.base.AbstractProvider;
import org.apache.velocity.tools.generic.ImportSupport;
import org.apache.velocity.tools.generic.JsonTool;
import org.apache.velocity.tools.generic.XmlTool;
import org.junit.Test;
import org.mockserver.templates.engine.helpers.TemplateFaker;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.fail;

/**
 * Every public method of the template tools and the faker, inherited ones included, is enumerated by reflection and
 * must be classified: one that only parses or generates, or one that reads a file, classpath resource or URL, which
 * the isolated tools must override to throw and the sandbox must refuse. A method a library upgrade adds is in
 * neither list, so it fails these tests until someone decides which it is.
 */
public class IsolatedTemplateToolsTest {

    private static final Set<String> OBJECT_AND_ITERABLE = Set.of("equals", "hashCode", "toString", "getClass", "notify", "notifyAll", "wait", "forEach", "spliterator");

    // configure only applies the tool configuration: SafeConfig locks it after the first call
    private static final Set<String> JSON_TOOL_PARSES = Set.of("parse", "root", "get", "keys", "keySet", "iterator", "size",
        "isSafeMode", "isConfigLocked", "configure", "isRemoteURL", "getProtocol", "getContentTypeAttribute");
    private static final Set<String> JSON_TOOL_READS = Set.of("read", "fetch", "acquireString", "acquireReader", "getResourceString", "getResourceReader", "setSafeMode");

    private static final Set<String> XML_TOOL_PARSES = Set.of("parse", "get", "getName", "getNodeName", "getPath", "attr", "attributes", "isEmpty", "size",
        "iterator", "getFirst", "getLast", "find", "getParent", "parents", "children", "getText");
    // configure, isSafeMode and isConfigLocked only concern the tool configuration, which the wrapper does not expose
    private static final Set<String> XML_TOOL_CONFIGURATION = Set.of("configure", "isSafeMode", "isConfigLocked");
    // node gives a DOM node, which can load another document through DOM Load and Save
    private static final Set<String> XML_TOOL_READS = Set.of("read", "fetch", "node");

    // types through which a faker method could reach a file, URL or class, or change the faker every template shares
    private static final List<Class<?>> RISKY_TYPES = List.of(java.nio.file.Path.class, java.net.URL.class, java.net.URI.class, File.class,
        Class.class, ClassLoader.class, Callable.class, java.io.InputStream.class, java.io.Reader.class,
        net.datafaker.service.FakeValuesService.class, net.datafaker.service.FakerContext.class, java.util.Random.class);

    // datafaker can read a string as an expression, as expression() does, or turn it into a URL, so every method that
    // takes text is listed once someone has checked that it only generates; a method an upgrade adds fails the test.
    // getMethod returns a java.lang.reflect.Method, every member of which SecureUberspector refuses.
    private static final Set<String> FAKER_METHODS_TAKING_TEXT = Set.of("bothify", "csv", "examplify", "getMethod", "json", "jsona",
        "letterify", "locale", "numerify", "regexify", "resolve", "templatify");
    private static final Set<String> PROVIDER_METHODS_TAKING_TEXT = Set.of("Address.countyByZipCode", "Address.latLon", "Address.lonLat",
        "Address.zipCodeByState", "Country.flag", "Credentials.userId", "Database.jdbcDriver", "Database.jdbcUrl", "Database.port",
        "Database.supportsJson", "Database.supportsTransactions", "Database.supportsWindowFunctions", "Domain.firstLevelDomain",
        "Domain.fullDomain", "Domain.secondLevelDomain", "Domain.validDomain", "Dota2.heroQuote", "DrivingLicense.drivingLicense",
        "File.fileName", "Finance.iban", "Http.responseBody", "Internet.emailAddress", "Internet.image", "Internet.macAddress",
        "Internet.safeEmailAddress", "Internet.slug", "Options.nextElement", "Options.option", "Options.subset", "Selection.oneOf",
        "Selection.setOf", "Time.between", "Time.future", "Time.past", "TimeAndDate.between", "TimeAndDate.birthday",
        "TimeAndDate.future", "TimeAndDate.past", "Tire.code", "Twitter.getLink", "Twitter.text", "Unique.fetchFromYaml",
        "Vehicle.licensePlate", "Vehicle.model");

    // pick a random constant of an enum class the template already holds; they load nothing
    private static final Set<String> PROVIDER_METHODS_TAKING_AN_ENUM_CLASS = Set.of("Options.option", "Selection.oneOf");

    private static List<Method> publicInstanceAndStaticMethods(Class<?> type) {
        return Arrays.asList(type.getMethods());
    }

    // getClass is Object's, and SecureUberspector already refuses every method of a Class but its name
    private static boolean declaredByObject(Method method) {
        return method.getDeclaringClass() == Object.class;
    }

    private static Object argumentFor(Class<?> parameterType) {
        if (parameterType == boolean.class) {
            return false;
        }
        if (parameterType == String.class || parameterType == Object.class) {
            return new File("pom.xml").getAbsolutePath();
        }
        return null;
    }

    private static Throwable invocationFailure(Object target, Method method) {
        Object[] arguments = Arrays.stream(method.getParameterTypes()).map(IsolatedTemplateToolsTest::argumentFor).toArray();
        try {
            method.invoke(target, arguments);
            return null;
        } catch (InvocationTargetException thrown) {
            return thrown.getCause();
        } catch (IllegalAccessException inaccessible) {
            throw new AssertionError(inaccessible);
        }
    }

    // ---- $json ----

    @Test
    public void everyPublicJsonToolMethodIsClassified() {
        List<String> unclassified = new ArrayList<>();
        for (Method method : publicInstanceAndStaticMethods(JsonTool.class)) {
            String name = method.getName();
            if (!OBJECT_AND_ITERABLE.contains(name) && !JSON_TOOL_PARSES.contains(name) && !JSON_TOOL_READS.contains(name)) {
                unclassified.add(method.toGenericString());
            }
        }
        assertThat("classify each new JsonTool or ImportSupport method as parsing or reading: " + unclassified, unclassified, is(empty()));
    }

    @Test
    public void everyJsonToolMethodThatReadsIsOverriddenToThrow() throws Exception {
        IsolatedJsonTool tool = new IsolatedJsonTool();
        for (Method method : publicInstanceAndStaticMethods(JsonTool.class)) {
            if (JSON_TOOL_READS.contains(method.getName())) {
                Method isolated = IsolatedJsonTool.class.getMethod(method.getName(), method.getParameterTypes());
                assertThat(method.toGenericString(), isolated.getDeclaringClass().getName(), is(IsolatedJsonTool.class.getName()));
                assertThat(method.toGenericString(), invocationFailure(tool, isolated), instanceOf(UnsupportedOperationException.class));
            }
        }
    }

    // ---- $xml ----

    @Test
    public void everyPublicXmlToolMethodIsClassified() {
        List<String> unclassified = new ArrayList<>();
        for (Method method : publicInstanceAndStaticMethods(XmlTool.class)) {
            String name = method.getName();
            if (!OBJECT_AND_ITERABLE.contains(name) && !XML_TOOL_PARSES.contains(name) && !XML_TOOL_CONFIGURATION.contains(name) && !XML_TOOL_READS.contains(name)) {
                unclassified.add(method.toGenericString());
            }
        }
        assertThat("classify each new XmlTool method as parsing or reading: " + unclassified, unclassified, is(empty()));
    }

    @Test
    public void theXmlWrapperOffersEveryParsingMethodAndNoOther() {
        Set<String> offered = new HashSet<>();
        for (Method method : publicInstanceAndStaticMethods(IsolatedXmlTool.class)) {
            String name = method.getName();
            if (OBJECT_AND_ITERABLE.contains(name)) {
                continue;
            }
            offered.add(name);
            if (!XML_TOOL_PARSES.contains(name) && !XML_TOOL_READS.contains(name)) {
                fail("IsolatedXmlTool offers " + method.toGenericString() + ", which is not a classified XmlTool method");
            }
            // a plain tool, a DOM node or an import helper could read again
            for (Class<?> unsafe : List.of(XmlTool.class, org.w3c.dom.Node.class, ImportSupport.class)) {
                if (unsafe.isAssignableFrom(method.getReturnType())) {
                    fail(method.toGenericString() + " returns " + unsafe.getName());
                }
            }
        }
        assertThat(offered.containsAll(XML_TOOL_PARSES), is(true));
    }

    @Test
    public void everyXmlToolMethodThatReadsThrowsOnTheWrapper() throws Exception {
        IsolatedXmlTool tool = new IsolatedXmlTool().parse("<a><b/></a>");
        for (String name : XML_TOOL_READS) {
            for (Method method : publicInstanceAndStaticMethods(IsolatedXmlTool.class)) {
                if (method.getName().equals(name)) {
                    assertThat(method.toGenericString(), invocationFailure(tool, method), instanceOf(UnsupportedOperationException.class));
                }
            }
        }
        // every navigation result is a wrapper again, so it cannot read either
        assertThat(invocationFailure(tool.getFirst(), IsolatedXmlTool.class.getMethod("read", String.class)), instanceOf(UnsupportedOperationException.class));
        assertThat(invocationFailure(tool.find("//b"), IsolatedXmlTool.class.getMethod("fetch", String.class)), instanceOf(UnsupportedOperationException.class));
        assertThat(tool.get("b"), instanceOf(IsolatedXmlTool.class));
        assertThat(tool.iterator().next(), instanceOf(IsolatedXmlTool.class));
    }

    // ---- $faker ----

    private static boolean risky(Class<?> type) {
        for (Class<?> riskyType : RISKY_TYPES) {
            if (riskyType.isAssignableFrom(type) || (type.isArray() && riskyType.isAssignableFrom(type.getComponentType()))) {
                return true;
            }
        }
        return false;
    }

    private static boolean refusedBySandbox(Method method) {
        return NamespaceIsolationUberspector.DENIED_FAKER_METHODS.contains(method.getName())
            || NamespaceIsolationUberspector.DENIED_TYPES.stream().anyMatch(denied -> denied.isAssignableFrom(method.getReturnType()));
    }

    @Test
    public void everyFakerMethodThatReachesAFileUrlClassOrSharedStateIsRefusedBySandbox() {
        List<String> unrefused = new ArrayList<>();
        for (Method method : publicInstanceAndStaticMethods(TemplateFaker.class)) {
            boolean reaches = risky(method.getReturnType()) || Arrays.stream(method.getParameterTypes()).anyMatch(IsolatedTemplateToolsTest::risky);
            if (reaches && !declaredByObject(method) && !refusedBySandbox(method)) {
                unrefused.add(method.toGenericString());
            }
        }
        assertThat("add these to NamespaceIsolationUberspector: " + unrefused, unrefused, is(empty()));
        // evaluates "#{provider.method 'args'}" by reflection, out of the sandbox's reach, so it is refused by name
        assertThat(NamespaceIsolationUberspector.DENIED_FAKER_METHODS.contains("expression"), is(true));
    }

    private static boolean takesText(Method method) {
        for (Class<?> parameterType : method.getParameterTypes()) {
            Class<?> type = parameterType.isArray() ? parameterType.getComponentType() : parameterType;
            if (type == String.class || type == CharSequence.class || type == Object.class) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void everyFakerAndProviderMethodTakingTextIsKnownToOnlyGenerate() {
        List<String> unclassified = new ArrayList<>();
        Set<Class<?>> providers = new HashSet<>();
        for (Method method : publicInstanceAndStaticMethods(TemplateFaker.class)) {
            if (AbstractProvider.class.isAssignableFrom(method.getReturnType())) {
                providers.add(method.getReturnType());
            }
            if (takesText(method) && !declaredByObject(method) && !refusedBySandbox(method) && !FAKER_METHODS_TAKING_TEXT.contains(method.getName())) {
                unclassified.add(method.toGenericString());
            }
        }
        for (Class<?> provider : providers) {
            for (Method method : provider.getMethods()) {
                String name = method.getDeclaringClass().getSimpleName() + "." + method.getName();
                if (takesText(method) && !declaredByObject(method) && !"equals".equals(method.getName()) && !PROVIDER_METHODS_TAKING_TEXT.contains(name)) {
                    unclassified.add(name + " " + method.toGenericString());
                }
            }
        }
        assertThat("check that each only generates, then list it, or refuse it in NamespaceIsolationUberspector: " + unclassified, unclassified, is(empty()));
    }

    @Test
    public void noFakerProviderMethodReachesAFileUrlClassOrSharedState() {
        List<String> risky = new ArrayList<>();
        Set<Class<?>> providers = new HashSet<>();
        for (Method method : publicInstanceAndStaticMethods(TemplateFaker.class)) {
            if (AbstractProvider.class.isAssignableFrom(method.getReturnType())) {
                providers.add(method.getReturnType());
            }
        }
        assertThat(providers.size() > 50, is(true));
        for (Class<?> provider : providers) {
            for (Method method : provider.getMethods()) {
                boolean reaches = risky(method.getReturnType()) || Arrays.stream(method.getParameterTypes()).anyMatch(IsolatedTemplateToolsTest::risky);
                // the sandbox refuses names only on the faker itself, so a provider method is covered only by its result
                boolean refused = NamespaceIsolationUberspector.DENIED_TYPES.stream().anyMatch(denied -> denied.isAssignableFrom(method.getReturnType()));
                if (reaches && !refused && !declaredByObject(method) && !PROVIDER_METHODS_TAKING_AN_ENUM_CLASS.contains(method.getDeclaringClass().getSimpleName() + "." + method.getName())) {
                    risky.add(provider.getSimpleName() + "." + method.toGenericString());
                }
            }
        }
        assertThat("decide whether the sandbox must refuse these: " + risky, risky, is(empty()));
    }
}
