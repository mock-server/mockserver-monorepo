package org.mockserver.mock;

import org.mockserver.model.ObjectWithJsonToString;

import java.util.Map;
import java.util.Objects;

/**
 * @author jamesdbloom
 */
public class OpenAPIExpectation extends ObjectWithJsonToString {

    private int hashCode;
    private String specUrlOrPayload;
    private Map<String, Object> operationsAndResponses;
    private String contextPathPrefix;
    private String specKey;

    public static OpenAPIExpectation openAPIExpectation() {
        return new OpenAPIExpectation();
    }

    /**
     * Specify the OpenAPI and operations and responses to create matchers and example responses for:
     *
     * <p>
     * <pre>
     * // Create from a publicly hosted HTTP location (json or yaml)
     * openAPIExpectation("https://raw.githubusercontent.com/OAI/OpenAPI-Specification/master/examples/v3.0/petstore-expanded.yaml", ImmutableMap.of(
     *     "listPets", "500",
     *     "createPets", "default",
     *     "showPetById", "200"
     * ));
     *
     * // Create from a file on the local filesystem (json or yaml)
     * openAPIExpectation("file://Users/myuser/git/mockserver/mockserver-core/src/test/resources/org/mockserver/openapi/openapi_petstore_example.json", ImmutableMap.of(
     *     "listPets", "500",
     *     "createPets", "default",
     *     "showPetById", "200"
     * ));
     *
     * // Create from a classpath resource in the /api package (json or yaml)
     * openAPIExpectation("org/mockserver/openapi/openapi_petstore_example.json", ImmutableMap.of(
     *     "listPets", "500",
     *     "createPets", "default",
     *     "showPetById", "200"
     * ));
     *
     * // Create from an OpenAPI payload (json or yaml)
     * openAPIExpectation("{\"openapi\": \"3.0.0\", \"info\": { ...", ImmutableMap.of(
     *     "listPets", "500",
     *     "createPets", "default",
     *     "showPetById", "200"
     * ));
     * </pre>
     *
     * @param specUrlOrPayload       the OpenAPI to match against by URL or payload
     * @param operationsAndResponses operations and responses to use for each example response where the key is the operationId in the OpenAPI and the value is either a status code string (e.g. "200") or an object with "statusCode" and optional "exampleName"
     * @return the OpenAPIExpectation
     */
    public static OpenAPIExpectation openAPIExpectation(String specUrlOrPayload, Map<String, Object> operationsAndResponses) {
        return new OpenAPIExpectation()
            .withSpecUrlOrPayload(specUrlOrPayload)
            .withOperationsAndResponses(operationsAndResponses);
    }

    @SuppressWarnings("unused")
    public static OpenAPIExpectation openAPIExpectationWithStringResponses(String specUrlOrPayload, Map<String, String> operationsAndResponses) {
        return new OpenAPIExpectation()
            .withSpecUrlOrPayload(specUrlOrPayload)
            .withOperationsAndResponses(new java.util.LinkedHashMap<>(operationsAndResponses));
    }

    /**
     * Specify the OpenAPI to create matchers and example responses for:
     *
     * <p>
     * <pre>
     * // Create from a publicly hosted HTTP location (json or yaml)
     * openAPIExpectation("https://raw.githubusercontent.com/OAI/OpenAPI-Specification/master/examples/v3.0/petstore-expanded.yaml", ImmutableMap.of(
     *     "listPets", "500",
     *     "createPets", "default",
     *     "showPetById", "200"
     * ));
     *
     * // Create from a file on the local filesystem (json or yaml)
     * openAPIExpectation("file://Users/myuser/git/mockserver/mockserver-core/src/test/resources/org/mockserver/openapi/openapi_petstore_example.json", ImmutableMap.of(
     *     "listPets", "500",
     *     "createPets", "default",
     *     "showPetById", "200"
     * ));
     *
     * // Create from a classpath resource in the /api package (json or yaml)
     * openAPIExpectation("org/mockserver/openapi/openapi_petstore_example.json", ImmutableMap.of(
     *     "listPets", "500",
     *     "createPets", "default",
     *     "showPetById", "200"
     * ));
     *
     * // Create from an OpenAPI payload (json or yaml)
     * openAPIExpectation("{\"openapi\": \"3.0.0\", \"info\": { ...", ImmutableMap.of(
     *     "listPets", "500",
     *     "createPets", "default",
     *     "showPetById", "200"
     * ));
     * </pre>
     *
     * @param specUrlOrPayload the OpenAPI to match against by URL or payload
     * @return the OpenAPIExpectation
     */
    public static OpenAPIExpectation openAPIExpectation(String specUrlOrPayload) {
        return new OpenAPIExpectation()
            .withSpecUrlOrPayload(specUrlOrPayload);
    }

    public String getSpecUrlOrPayload() {
        return specUrlOrPayload;
    }

    /**
     * Specify the OpenAPI specification:
     *
     * <p>
     * <pre>
     * // Create from a publicly hosted HTTP location (json or yaml)
     * withSpecUrlOrPayload("https://raw.githubusercontent.com/OAI/OpenAPI-Specification/master/examples/v3.0/petstore-expanded.yaml");
     *
     * // Create from a file on the local filesystem (json or yaml)
     * withSpecUrlOrPayload("file://Users/myuser/git/mockserver/mockserver-core/src/test/resources/org/mockserver/openapi/openapi_petstore_example.json");
     *
     * // Create from a classpath resource in the /api package (json or yaml)
     * withSpecUrlOrPayload("org/mockserver/openapi/openapi_petstore_example.json");
     *
     * // Create from an OpenAPI payload (json or yaml)
     * withSpecUrlOrPayload("{\"openapi\": \"3.0.0\", \"info\": { ...");
     * </pre>
     *
     * @param specUrlOrPayload the OpenAPI to match against by URL or payload
     * @return this OpenAPIExpectation
     */
    public OpenAPIExpectation withSpecUrlOrPayload(String specUrlOrPayload) {
        this.specUrlOrPayload = specUrlOrPayload;
        return this;
    }

    public Map<String, Object> getOperationsAndResponses() {
        return operationsAndResponses;
    }

    /**
     * The operations and responses to use for each example response where the key is the operationId in the OpenAPI
     * and the value is either:
     * <ul>
     *   <li>a String response status code (e.g. "200", "400", "default")</li>
     *   <li>a Map/object with "statusCode" (required) and optional "exampleName" to select a specific named example</li>
     * </ul>
     *
     * @param operationsAndResponses operations and responses to use for each example response
     * @return this OpenAPIExpectation
     */
    public OpenAPIExpectation withOperationsAndResponses(Map<String, Object> operationsAndResponses) {
        this.operationsAndResponses = operationsAndResponses;
        return this;
    }

    @SuppressWarnings("unused")
    public OpenAPIExpectation withOperationsAndStringResponses(Map<String, String> operationsAndResponses) {
        this.operationsAndResponses = new java.util.LinkedHashMap<>(operationsAndResponses);
        return this;
    }

    public String getContextPathPrefix() {
        return contextPathPrefix;
    }

    public OpenAPIExpectation withContextPathPrefix(String contextPathPrefix) {
        this.contextPathPrefix = contextPathPrefix;
        return this;
    }

    public String getSpecKey() {
        return specKey;
    }

    /**
     * Names the namespace of the expectations this spec creates, so importing a changed version of the spec under the
     * same key replaces the previous version's expectations, wherever the spec comes from. Without a key, an inline
     * spec is namespaced by its title and a hash of its text, so an edited inline spec gets a new namespace and the
     * previous version's expectations stay. Give each different spec its own key.
     *
     * <p>A key is 1 to 64 characters, each a letter, digit, {@code '.'}, {@code '_'} or {@code '-'}, starting with a
     * letter or digit; case matters. The expectation ids become {@code openapi:key=<specKey>:<operationId>}, which never
     * collide with the ids of a spec imported without a key.
     *
     * @param specKey the key, or {@code null} for none
     * @return this OpenAPIExpectation
     */
    public OpenAPIExpectation withSpecKey(String specKey) {
        this.specKey = specKey;
        this.hashCode = 0;
        return this;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        if (hashCode() != o.hashCode()) {
            return false;
        }
        OpenAPIExpectation that = (OpenAPIExpectation) o;
        return Objects.equals(specUrlOrPayload, that.specUrlOrPayload) &&
            Objects.equals(operationsAndResponses, that.operationsAndResponses) &&
            Objects.equals(contextPathPrefix, that.contextPathPrefix) &&
            Objects.equals(specKey, that.specKey);
    }

    @Override
    public int hashCode() {
        if (hashCode == 0) {
            hashCode = Objects.hash(specUrlOrPayload, operationsAndResponses, contextPathPrefix, specKey);
        }
        return hashCode;
    }
}
