package org.mockserver.mock;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.serialization.ExpectationSerializer;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/**
 * What in an expectation reaches a server file, class, callback client, named counter or another expectation's
 * template. Most cases go through the real deserializer and serializer, so they are checked in the form a bound
 * caller's expectation is; the raw-body cases check the text the deserializer would read, before it reads it.
 */
public class ServerResourceUseTest {

    private static final ExpectationSerializer SERIALIZER = new ExpectationSerializer(new MockServerLogger());

    private static String of(String expectationJson) {
        Expectation expectation = SERIALIZER.deserializeArray("[" + expectationJson + "]", false)[0];
        return ServerResourceUse.of(SERIALIZER.serialize(expectation), false);
    }

    private static String raw(String body) {
        return ServerResourceUse.of(body, false);
    }

    private static String template(String templateType, String template) {
        return "{\"httpRequest\":{\"path\":\"/a\"},\"httpResponseTemplate\":{\"templateType\":\"" + templateType + "\",\"template\":\"" + template + "\"}}";
    }

    @Test
    public void aPlainExpectationOrSelfContainedTemplateReachesNothing() {
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponse\":{\"body\":\"color: #fff; fetch('/x')\"}}"), nullValue());
        assertThat(of(template("VELOCITY", "#set($a = 1)#if($a == 1)#foreach($i in [1..2])$i#end#elseif($a)#end#define($d)x#end$d $request.path")), nullValue());
        assertThat(of(template("MUSTACHE", "{{#jsonPath}}$.a[?(@.b)]{{/jsonPath}}")), nullValue());
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":{\"$schema\":\"http://json-schema.org/draft-07/schema#\",\"definitions\":{\"x\":{}},\"$ref\":\"#/definitions/x\"}}},\"httpResponse\":{}}"), nullValue());
        assertThat(of("{\"httpRequest\":{\"path\":\"/files/config.json\"},\"httpResponse\":{}}"), nullValue());
    }

    @Test
    public void findsVelocityParseAndIncludeInAnyCaseOrBraceForm() {
        for (String template : List.of("#parse('t0')", "#include('t0')", "#{parse}('t0')", "#{include}('t0')", "#Parse('t0')", "#INCLUDE ('t0')",
            "#parse($name)", "#set($x = \\\"#parse('t0')\\\")")) {
            assertThat(template, of(template("VELOCITY", template)), containsString("#parse or #include"));
        }
    }

    @Test
    public void findsAVelocityEvaluateWhichCanBuildAParseOrInclude() {
        for (String template : List.of("#evaluate($x)", "#{evaluate}($x)", "#Evaluate ('#pa' + 'rse')")) {
            assertThat(template, of(template("VELOCITY", template)), containsString("#evaluate"));
        }
    }

    @Test
    public void findsAJavaScriptTemplateInAnyFieldAndCase() {
        assertThat(of(template("JAVASCRIPT", "return {};")), containsString("JavaScript template"));
        assertThat(raw("{\"httpRequest\":{\"path\":\"/a\"},\"httpSseResponse\":{\"TemplateType\":\"javascript\",\"events\":[{\"data\":\"x\"}]}}"), containsString("JavaScript template"));
        assertThat(raw("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponse\":{\"body\":\"templateType JAVASCRIPT\"}}"), nullValue());
    }

    @Test
    public void leavesVelocityMacrosToTheEngineWhichKeepsThemToTheirTemplate() {
        assertThat(of(template("VELOCITY", "#macro(m)x#end#m() #m")), nullValue());
    }

    @Test
    public void leavesTheTemplateToolsToTheEngineWhichRefusesTheirReadsWhenTheTemplateRenders() {
        // checking text could never be complete, and plain text such as jQuery's $ beside fetch( is not a tool read
        for (String template : List.of("$json.read('/etc/hosts')", "$json.getResourceString('x')", "$xml.fetch('http://h/')", "$('#a'); fetch('/x')")) {
            assertThat(template, of(template("VELOCITY", template)), nullValue());
        }
    }

    @Test
    public void findsAVelocityTemplateOnlyWhenClassLoadingIsAllowed() {
        String velocity = SERIALIZER.serialize(SERIALIZER.deserializeArray("[" + template("VELOCITY", "$request.path") + "]", false)[0]);
        assertThat(ServerResourceUse.of(velocity, false), nullValue());
        assertThat(ServerResourceUse.of(velocity, true), containsString("Velocity template, which can load any class"));
        assertThat(ServerResourceUse.of(SERIALIZER.serialize(SERIALIZER.deserializeArray("[" + template("MUSTACHE", "{{request.path}}") + "]", false)[0]), true), nullValue());
        assertThat(ServerResourceUse.of("{\"httpRequest\":{\"path\":\"/a\"},\"httpSseResponse\":{\"templateType\":\"velocity\",\"events\":[]}}", true), containsString("Velocity template"));
    }

    @Test
    public void findsNamedCountersEveryNamespaceShares() {
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponse\":{},\"rateLimit\":{\"name\":\"team-b-bucket\",\"limit\":1,\"windowMillis\":60000}}"), containsString("rateLimit.name"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponse\":{},\"rateLimit\":{\"limit\":1,\"windowMillis\":60000}}"), nullValue());
        assertThat(raw("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponse\":{},\"httpChaos\":{\"quotaName\":\"q\",\"quotaLimit\":1,\"quotaWindowMillis\":1000}}"), containsString("quotaName"));
        assertThat(raw("{\"httpRequest\":{\"path\":\"/a\"},\"grpcChaos\":{\"QUOTANAME\":\"q\"}}"), containsString("quotaName"));
        assertThat(raw("{\"httpRequest\":{\"path\":\"/a\"},\"httpLlmResponse\":{\"chaos\":{\"quotaName\":\"q\"}}}"), containsString("quotaName"));
    }

    @Test
    public void checksARawBodyIgnoringCaseAsTheDeserializerReadsIt() {
        assertThat(raw("[{\"specUrlOrPayload\":\"/no/such/file.yaml\"}]"), containsString("specUrlOrPayload"));
        assertThat(raw("[{\"SPECURLORPAYLOAD\":\"http://127.0.0.1:1/x\"}]"), containsString("specUrlOrPayload"));
        assertThat(raw("{httpRequest:{path:'/a'}, httpResponse:{body:{TYPE:'file', filePath:'/etc/hosts'}}}"), containsString("FILE body"));
        assertThat(raw("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"JSON_SCHEMA\",\"JSONSCHEMA\":\"/etc/secret.yaml\"}},\"httpResponse\":{}}"), containsString("not given inline"));
        assertThat(raw("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"XML_SCHEMA\",\"xmlSchema\":\"/etc/secret.conf\"}},\"httpResponse\":{}}"), containsString("not given inline"));
        assertThat(raw("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponseTemplate\":{\"templateType\":\"VELOCITY\",\"TemplateFile\":\"ca.key\"}}"), containsString("templateFile"));
        assertThat(raw("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":\"{\\\"$schema\\\":\\\"http://json-schema.org/draft-07/schema#\\\",\\\"type\\\":\\\"object\\\"}\"}},\"httpResponse\":{}}"), nullValue());
        assertThat(raw("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponse\":{\"body\":\"x\"}}"), nullValue());
    }

    @Test
    public void findsEveryBodyAndActionThatReadsAServerFileOrRunsServerCode() {
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponse\":{\"body\":{\"type\":\"FILE\",\"filePath\":\"/etc/hosts\"}}}"), containsString("FILE body"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"FILE\",\"filePath\":\"persistedExpectations.json\"}},\"httpResponse\":{}}"), containsString("FILE body"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"steps\":[{\"httpResponse\":{\"body\":{\"type\":\"FILE\",\"filePath\":\"/x/{{request.path}}\",\"templatedFilePath\":true}}}]}"), notNullValue());
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"WASM\",\"moduleName\":\"m\"}},\"httpResponse\":{}}"), containsString("WASM"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponseTemplate\":{\"templateType\":\"VELOCITY\",\"templateFile\":\"ca.key\"}}"), containsString("templateFile"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpForwardTemplate\":{\"templateType\":\"MUSTACHE\",\"templateFile\":\"ca.key\"}}"), containsString("templateFile"));
        assertThat(of("{\"httpRequest\":{\"specUrlOrPayload\":\"file:/etc/spec.json\",\"operationId\":\"o\"},\"httpResponse\":{}}"), containsString("specUrlOrPayload"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpForwardValidateAction\":{\"specUrlOrPayload\":\"/etc/spec.json\",\"host\":\"h\"}}"), containsString("specUrlOrPayload"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponseClassCallback\":{\"callbackClass\":\"a.B\"}}"), containsString("class callback"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponse\":{},\"afterActions\":[{\"httpClassCallback\":{\"callbackClass\":\"a.B\"}}]}"), containsString("class callback"));
    }

    @Test
    public void findsObjectCallbacksWhereverTheyAre() {
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponseObjectCallback\":{\"clientId\":\"other-team\"}}"), containsString("object callback"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpForwardObjectCallback\":{\"clientId\":\"other-team\"}}"), containsString("object callback"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponse\":{},\"afterActions\":[{\"httpObjectCallback\":{\"clientId\":\"other-team\"}}]}"), containsString("object callback"));
    }

    @Test
    public void findsSchemaFileReferencesAndSchemasThatLoadOtherDocuments() {
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"XML_SCHEMA\",\"xmlSchema\":\"/etc/x.xsd\"}},\"httpResponse\":{}}"), containsString("schema file"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"JSON_RPC\",\"method\":\"m\",\"paramsSchema\":\"/etc/x.json\"}},\"httpResponse\":{}}"), containsString("schema file"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"GRAPHQL\",\"query\":\"{a}\",\"variablesSchema\":\"/etc/x.json\"}},\"httpResponse\":{}}"), containsString("schema file"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\"},\"httpLlmResponse\":{\"provider\":\"OPENAI\",\"completion\":{\"text\":\"x\",\"outputSchema\":\"/etc/x.json\"}}}"), containsString("schema file"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":{\"$ref\":\"file:///etc/x.json\"}}},\"httpResponse\":{}}"), containsString("reference to another document"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\",\"pathParameters\":{\"id\":[{\"schema\":{\"$ref\":\"other.json#/x\"}}]}},\"httpResponse\":{}}"), containsString("reference to another document"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":{\"$schema\":\"file:///etc/meta.json\"}}},\"httpResponse\":{}}"), containsString("$schema"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"GRAPHQL\",\"query\":\"{a}\",\"variablesSchema\":{\"$ref\":\"file:///x\"}}},\"httpResponse\":{}}"), containsString("reference to another document"));
        assertThat(of("{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"XML_SCHEMA\",\"xmlSchema\":\"<xs:schema xmlns:xs='http://www.w3.org/2001/XMLSchema'><xs:include schemaLocation='/etc/x.xsd'/></xs:schema>\"}},\"httpResponse\":{}}"), containsString("loads another document"));
    }

    @Test
    public void whatCannotBeReadIsReportedRatherThanPassed() {
        assertThat(ServerResourceUse.of("{not json", false), containsString("could not be inspected"));
    }
}
