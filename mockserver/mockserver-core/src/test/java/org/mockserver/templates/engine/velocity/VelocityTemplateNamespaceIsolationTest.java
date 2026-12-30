package org.mockserver.templates.engine.velocity;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.serialization.model.HttpResponseDTO;
import org.mockserver.templates.engine.TemplateEvaluationException;
import org.mockserver.templates.engine.TemplateRenderScope;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * One engine renders every expectation's templates. While {@code controlPlaneNamespaceMapping} is set nothing one
 * template stores there may be reached by another, and no template may read a server file or URL: repository names
 * carry random bits, an inline macro is visible only in the template that defines it, the {@code $json} and
 * {@code $xml} tools only parse, and the sandbox refuses the faker's file and expression methods and every object
 * that can read a file. Without a mapping the engine is as before. The engine follows the mapping when it changes.
 */
public class VelocityTemplateNamespaceIsolationTest {

    private static final String TEAM_B = "#macro(secretB)team-b-secret#end#macro(fmt)B-MACRO#end B #secretB #fmt()";
    private static final String TEAM_A = "#macro(fmt)A-MACRO#end A #secretB #fmt()";

    private final HttpRequest request = request().withPath("/somePath");

    private static Configuration mapped() {
        return configuration().controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments"), "scope:team-b", Set.of("search")));
    }

    private static Map<?, ?> templateNames(VelocityTemplateEngine engine) throws Exception {
        Field holderField = VelocityTemplateEngine.class.getDeclaredField("engineHolder");
        holderField.setAccessible(true);
        Object holder = holderField.get(engine);
        Field field = holder.getClass().getDeclaredField("templateNames");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(holder);
    }

    private static String renderOrFailure(VelocityTemplateEngine engine, String template, HttpRequest request) {
        try {
            return engine.renderTemplate(template, request);
        } catch (RuntimeException failure) {
            StringBuilder messages = new StringBuilder();
            for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
                messages.append(cause).append('\n');
            }
            return messages.toString();
        }
    }

    private static File secretFile(String suffix, String content) throws Exception {
        File file = Files.createTempFile("namespace-isolation", suffix).toFile();
        file.deleteOnExit();
        Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
        return file;
    }

    // ---- template repository names ----

    @Test
    public void withAMappingAnotherTemplateCannotBeIncludedOrParsedBySequentialName() {
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), mapped());
        assertThat(engine.renderTemplate("team-b-secret for $request.path", request), is("team-b-secret for /somePath"));

        for (String guess : new String[]{"#include('t0')", "#parse('t0')", "#include('t1')", "#parse('t1')"}) {
            assertThat(guess, renderOrFailure(engine, guess, request), not(containsString("team-b-secret")));
        }
    }

    @Test
    public void withAMappingNamesCarryRandomBitsAndDifferBetweenEngines() throws Exception {
        VelocityTemplateEngine first = new VelocityTemplateEngine(new MockServerLogger(), mapped());
        VelocityTemplateEngine second = new VelocityTemplateEngine(new MockServerLogger(), mapped());
        first.renderTemplate("a $request.path", request);
        first.renderTemplate("b $request.path", request);
        second.renderTemplate("a $request.path", request);

        List<String> firstNames = templateNames(first).values().stream().map(String::valueOf).toList();
        assertThat(firstNames, everyItem(matchesPattern("t\\d+-[0-9a-f]{32}")));
        assertThat(firstNames.get(0).equals(firstNames.get(1)), is(false));
        assertThat(templateNames(second).get("a $request.path").equals(templateNames(first).get("a $request.path")), is(false));
    }

    @Test
    public void withoutAMappingNamesAreSequentialAsBefore() throws Exception {
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), configuration());
        engine.renderTemplate("a $request.path", request);
        engine.renderTemplate("b $request.path", request);

        assertThat(templateNames(engine).get("a $request.path"), is("t0"));
        assertThat(templateNames(engine).get("b $request.path"), is("t1"));
    }

    // ---- macros ----

    @Test
    public void withANamespaceMappingAMacroIsVisibleOnlyInTheTemplateThatDefinesIt() {
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), mapped());

        assertThat(engine.renderTemplate(TEAM_B, request), containsString("B team-b-secret B-MACRO"));
        String teamA = engine.renderTemplate(TEAM_A, request);

        assertThat(teamA, not(containsString("team-b-secret")));
        assertThat(teamA, containsString("A-MACRO"));
        assertThat(teamA, not(containsString("B-MACRO")));
    }

    @Test
    public void withoutAMappingMacrosStayGlobalToTheEngineAsBefore() {
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), configuration());

        engine.renderTemplate(TEAM_B, request);

        assertThat(engine.renderTemplate(TEAM_A, request), containsString("A team-b-secret B-MACRO"));
    }

    @Test
    public void theEngineFollowsTheMappingWhenItIsSetOrRemoved() throws Exception {
        Configuration configuration = configuration();
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), configuration);
        engine.renderTemplate(TEAM_B, request);
        assertThat(engine.renderTemplate(TEAM_A, request), containsString("team-b-secret"));
        assertThat(engine.renderTemplate("$json.class.name", request), is("org.apache.velocity.tools.generic.JsonTool"));

        configuration.controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments")));
        engine.renderTemplate(TEAM_B, request);
        assertThat(engine.renderTemplate(TEAM_A, request), not(containsString("team-b-secret")));
        assertThat(engine.renderTemplate("$json.class.name", request), is(IsolatedJsonTool.class.getName()));
        assertThat(String.valueOf(templateNames(engine).get(TEAM_A)), matchesPattern("t\\d+-[0-9a-f]{32}"));

        configuration.controlPlaneNamespaceMapping((Map<String, Set<String>>) null);
        engine.renderTemplate(TEAM_B, request);
        assertThat(engine.renderTemplate(TEAM_A, request), containsString("team-b-secret"));
        assertThat(engine.renderTemplate("$json.class.name", request), is("org.apache.velocity.tools.generic.JsonTool"));
        assertThat(templateNames(engine).get(TEAM_A), is("t1"));
    }

    // ---- scenario state, shared by every namespace ----

    @Test
    public void withAMappingNoTemplateReachesTheScenarioHelper() {
        // an unset scenario reads as Started, so a render that holds Started has reached the helper
        String byName = "$scenario.get('checkout-flow')";
        String byEvaluate = "#set($d='$')#evaluate(\"${d}scenario.get('checkout-flow')\")";
        String byPresence = "#if($scenario)present#{else}absent#end";
        String bySharedHelpers = "$now.BUILT_IN_HELPERS $uuid.BUILT_IN_HELPERS.scenario";

        VelocityTemplateEngine unmapped = new VelocityTemplateEngine(new MockServerLogger(), configuration());
        assertThat(unmapped.renderTemplate(byName, request), is("Started"));
        assertThat(unmapped.renderTemplate(byEvaluate, request), is("Started"));
        assertThat(unmapped.renderTemplate(byPresence, request), is("present"));

        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), mapped());
        assertThat(engine.renderTemplate(byName, request), is(byName));
        assertThat(engine.renderTemplate(byEvaluate, request), not(containsString("Started")));
        assertThat(engine.renderTemplate(byPresence, request), is("absent"));
        assertThat(renderOrFailure(engine, bySharedHelpers, request), not(containsString("ScenarioTemplateHelper")));
    }

    @Test
    public void theScenarioHelperFollowsTheMappingWhenItChanges() {
        Configuration configuration = configuration();
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), configuration);
        assertThat(engine.renderTemplate("$scenario.get('checkout-flow')", request), is("Started"));

        configuration.controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments")));
        assertThat(engine.renderTemplate("$scenario.get('checkout-flow')", request), is("$scenario.get('checkout-flow')"));

        configuration.controlPlaneNamespaceMapping(Map.of());
        assertThat(engine.renderTemplate("$scenario.get('checkout-flow')", request), is("Started"));
    }

    private static String renderFor(VelocityTemplateEngine engine, Configuration configuration, Expectation expectation, String template, HttpRequest request) {
        Object scope = TemplateRenderScope.enter(configuration, expectation);
        try {
            return engine.renderTemplate(template, request);
        } finally {
            TemplateRenderScope.exit(scope);
        }
    }

    @Test
    public void withAMappingATemplateOfAnExpectationWithNoNamespaceStillReachesTheScenarioHelper() {
        Configuration configuration = mapped();
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), configuration);
        Expectation administrators = new Expectation(request("/a")).thenRespond(response("a"));
        Expectation namespaced = new Expectation(request("/n")).withNamespace("payments").thenRespond(response("n"));
        String byName = "$scenario.get('checkout-flow')";
        String byEvaluate = "#set($d='$')#evaluate(\"${d}scenario.get('checkout-flow')\")";
        String byPresence = "#if($scenario)present#{else}absent#end";

        assertThat(renderFor(engine, configuration, administrators, byName, request), is("Started"));
        assertThat(renderFor(engine, configuration, administrators, byEvaluate, request), is("Started"));
        assertThat(renderFor(engine, configuration, administrators, byPresence, request), is("present"));

        for (Expectation notAdministrators : new Expectation[]{namespaced, null}) {
            assertThat(renderFor(engine, configuration, notAdministrators, byName, request), is(byName));
            assertThat(renderFor(engine, configuration, notAdministrators, byEvaluate, request), not(containsString("Started")));
            assertThat(renderFor(engine, configuration, notAdministrators, byPresence, request), is("absent"));
        }
        // the same parsed template, alternately for each, so nothing an administrator's render binds is kept
        assertThat(renderFor(engine, configuration, administrators, byPresence, request), is("present"));
        assertThat(renderFor(engine, configuration, namespaced, byPresence, request), is("absent"));
    }

    @Test
    public void withAMappingNoTemplateChangesTheConfigurationOfTheToolsEveryTemplateShares() {
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), mapped());
        String before = engine.renderTemplate("$number.format(1.5) $display.alt($null, 'none') $collection.split('a,b').size() $date.format('yyyy', $date.getDate())", request);
        assertThat(before, matchesPattern("1\\.5 none 2 \\d{4}"));

        for (String tool : List.of("number", "display", "collection", "date", "esc", "math")) {
            renderOrFailure(engine, "$" + tool + ".configure({'format': '#.0000', 'lockConfig': false, 'stringsDelimiter': ';', 'notDefaultText': 'X', 'locale': 'fr_FR', 'timezone': 'Pacific/Kiritimati'})", request);
        }

        assertThat(engine.renderTemplate("$number.format(1.5) $display.alt($null, 'none') $collection.split('a,b').size() $date.format('yyyy', $date.getDate())", request), is(before));
    }

    // ---- tools ----

    @Test
    public void withAMappingTheJsonAndXmlToolsStillParse() {
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), mapped());

        assertThat(engine.renderTemplate("$json.parse('{\"a\":{\"b\":[1,2]}}').get('a').get('b') $json.parse('{\"c\":3}').c #foreach($x in $json.parse('[1,2]'))$x;#end", request),
            is("[1, 2] 3 1;2;"));
        assertThat(engine.renderTemplate("$xml.parse('<a><b id=\"7\">hi</b><b>yo</b></a>').find('//b').size() $xml.b.id $xml.getFirst().getText() #foreach($n in $xml.find('//b'))[$n.getText()]#end $xml.find('//b').getParent().getNodeName()", request),
            is("2 7 hiyo [hi][yo] a"));
    }

    @Test
    public void withAMappingNoToolReadsAFileOrUrlHoweverItIsReached() throws Exception {
        String json = secretFile(".json", "{\"k\":\"TOP-SECRET-JSON\"}").getAbsolutePath();
        String xml = secretFile(".xml", "<x>TOP-SECRET-XML</x>").getAbsolutePath();
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), mapped());

        for (String template : List.of(
            "$json.read('" + json + "').k", "$json.fetch('file://" + json + "').k", "$json.getResourceString('" + json + "')",
            "$json.acquireString('file://" + json + "')", "#set($j = $json)$j.getResourceString('" + json + "')", "$!{json.getResourceReader('" + json + "')}",
            "$json.configure({'resource':'" + json + "'})$json.k",
            "$xml.read('" + xml + "')", "$xml.fetch('file://" + xml + "')", "$xml.parse('<a><b/></a>').getFirst().read('" + xml + "')",
            "$xml.parse('<a><b/></a>').find('//b').fetch('file://" + xml + "')",
            "$xml.parse('<!DOCTYPE a [<!ENTITY x SYSTEM \"file://" + xml + "\">]><a>&x;</a>').getText()",
            "$xml.parse('<a xmlns:xi=\"http://www.w3.org/2001/XInclude\"><xi:include href=\"file://" + xml + "\" parse=\"text\"/></a>').getText()",
            "$xml.parse('<a/>').node().getOwnerDocument().getImplementation().getFeature('LS','3.0').createLSParser(1, $null).parseURI('file://" + xml + "').getDocumentElement().getTextContent()"
        )) {
            assertThat(template, renderOrFailure(engine, template, request), not(containsString("TOP-SECRET")));
        }
        assertThat(renderOrFailure(engine, "$json.read('" + json + "')", request), containsString("$json.read is not available while controlPlaneNamespaceMapping is set"));
        assertThat(renderOrFailure(engine, "$xml.parse('<a/>').node()", request), containsString("$xml.node is not available while controlPlaneNamespaceMapping is set"));
        assertThat(renderOrFailure(engine, "$json.setSafeMode(false)", request), containsString("not available while controlPlaneNamespaceMapping is set"));
    }

    @Test
    public void withAMappingAResponseTemplateUsingAToolReadFailsWithoutTheFileContents() throws Exception {
        String key = secretFile(".key", "TOP-SECRET-KEY").getAbsolutePath();
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), mapped(), null);

        RuntimeException failure = org.junit.Assert.assertThrows(RuntimeException.class,
            () -> engine.executeTemplate("{ \"statusCode\": 200, \"body\": \"$json.getResourceString('" + key + "').trim()\" }", request, HttpResponseDTO.class));

        assertThat(String.valueOf(failure.getMessage()), not(containsString("TOP-SECRET")));
        assertThat(String.valueOf(failure.getMessage()), containsString("not available while controlPlaneNamespaceMapping is set"));
    }

    // ---- faker and the sandbox ----

    @Test
    public void withAMappingTheFakerStillGeneratesButCannotLoadFilesOrEvaluateExpressions() throws Exception {
        String yaml = secretFile(".yml", "en:\n  faker:\n    leaked:\n      value: TOP-SECRET-YAML\n").getAbsolutePath();
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), mapped());

        assertThat(engine.renderTemplate("#if($faker.name().firstName().length() > 0)named#end #if($faker.locale('de').address().city().length() > 0)city#end", request), is("named city"));
        for (String template : List.of(
            "$faker.expression(\"#{fakeValuesService.addUrl 'en' 'file://" + yaml + "'}\")",
            "$faker.fakeValuesService().addPath($faker.context.locale, $null)",
            "$faker.context", "$faker.getContext().setLocale($null)", "$faker.name().getFaker().fakeValuesService()",
            "$faker.addUrl($null, $null)", "$faker.addPath($null, $null)", "$faker.doWith($null, 1)"
        )) {
            assertThat(template, renderOrFailure(engine, template, request), containsString("not available to templates while controlPlaneNamespaceMapping is set"));
        }
        assertThat(renderOrFailure(engine, "$faker.resolve('leaked.value')", request), not(containsString("TOP-SECRET")));
    }

    @Test
    public void withAMappingAndClassLoadingDisallowedTheSandboxIsTheIsolationUberspector() {
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), mapped());

        assertThat(renderOrFailure(engine, "$request.class.forName('java.lang.Runtime')", request), not(containsString("class java.lang.Runtime")));
        assertThat(renderOrFailure(engine, "$json.parse('{}').class.classLoader", request), not(containsString("ClassLoader@")));
    }

    private static HttpResponse executeFor(VelocityTemplateEngine engine, Configuration configuration, Expectation expectation, String template, HttpRequest request) {
        Object scope = TemplateRenderScope.enter(configuration, expectation);
        try {
            return engine.executeTemplate(template, request, HttpResponseDTO.class);
        } finally {
            TemplateRenderScope.exit(scope);
        }
    }

    @Test
    public void withAMappingAndClassLoadingAllowedOnlyATemplateOfAnExpectationWithNoNamespaceRenders() {
        Configuration configuration = mapped();
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), configuration);
        Expectation administrators = new Expectation(request("/a")).thenRespond(response("a"));
        Expectation namespaced = new Expectation(request("/n")).withNamespace("payments").thenRespond(response("n"));
        String responseTemplate = "{ \"statusCode\": 200, \"body\": \"$request.path\" }";
        // stored while class loading is disallowed, so the namespaced template was accepted and renders
        assertThat(renderFor(engine, configuration, namespaced, "$request.path", request), is("/somePath"));

        configuration.velocityDisallowClassLoading(false);

        for (Expectation notAdministrators : new Expectation[]{namespaced, null}) {
            TemplateEvaluationException rendered = assertThrows(TemplateEvaluationException.class, () -> renderFor(engine, configuration, notAdministrators, "$request.path", request));
            TemplateEvaluationException executed = assertThrows(TemplateEvaluationException.class, () -> executeFor(engine, configuration, notAdministrators, responseTemplate, request));
            for (TemplateEvaluationException refused : List.of(rendered, executed)) {
                assertThat(refused.getMessage(), containsString("controlPlaneNamespaceMapping is set and velocityDisallowClassLoading is false"));
            }
        }
        assertThat(renderFor(engine, configuration, administrators, "$request.path", request), is("/somePath"));
        assertThat(executeFor(engine, configuration, administrators, responseTemplate, request).getBodyAsString(), is("/somePath"));

        configuration.velocityDisallowClassLoading(true);
        assertThat(renderFor(engine, configuration, namespaced, "$request.path", request), is("/somePath"));
    }

    @Test
    public void withoutAMappingAndClassLoadingAllowedEveryTemplateRendersAsBefore() {
        Configuration configuration = configuration().velocityDisallowClassLoading(false);
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), configuration);

        assertThat(renderFor(engine, configuration, new Expectation(request("/n")).withNamespace("payments").thenRespond(response("n")), "$request.path", request), is("/somePath"));
        assertThat(engine.renderTemplate("$request.path", request), is("/somePath"));
    }

    @Test
    public void withoutAMappingTheToolsAndFakerAreAsBefore() {
        VelocityTemplateEngine engine = new VelocityTemplateEngine(new MockServerLogger(), configuration());

        assertThat(engine.renderTemplate("$json.class.name $xml.class.name", request), is("org.apache.velocity.tools.generic.JsonTool org.apache.velocity.tools.generic.XmlTool"));
        assertThat(engine.renderTemplate("$faker.expression('#{Name.firstName}').length() > 0", request), not(containsString("not available")));
    }
}
