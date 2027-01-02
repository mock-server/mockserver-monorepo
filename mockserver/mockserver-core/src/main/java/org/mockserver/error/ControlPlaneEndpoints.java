package org.mockserver.error;

import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.validator.SchemaProblem;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/**
 * The answer to a request for a {@code /mockserver/...} path that no expectation matched and no control-plane
 * operation serves: {@code 404} naming the closest operation path, or {@code 405} with an {@code Allow} header when the
 * path is an operation's but the method is not. The operations are those of the REST API specification, read once, the
 * first time a request needs them.
 */
public final class ControlPlaneEndpoints {

    static final String PATH_PREFIX = "/mockserver/";
    private static final String SPEC = "org/mockserver/openapi/mock-server-openapi-embedded-model.yaml";
    private static final Set<String> HTTP_METHODS = Set.of("GET", "PUT", "POST", "DELETE", "PATCH", "HEAD", "OPTIONS");
    private static volatile Map<String, Set<String>> operations;
    private static volatile Map<Pattern, String> templates;

    private ControlPlaneEndpoints() {
    }

    /**
     * The error response for {@code request}, or null when its path is not under {@code /mockserver/}, or names an
     * operation that has its method (which a deployment may not serve, and answers as before).
     */
    public static HttpResponse unknownEndpointResponse(HttpRequest request) {
        String path = request.getPath() == null ? null : request.getPath().getValue();
        String method = request.getMethod() == null ? null : request.getMethod().getValue();
        if (path == null || method == null || !path.startsWith(PATH_PREFIX) || "OPTIONS".equalsIgnoreCase(method) || operations().isEmpty()) {
            return null;
        }
        String operationPath = operationPath(path);
        if (operationPath == null) {
            MockServerError.Builder error = MockServerError.error(ErrorKind.UNKNOWN_ENDPOINT, "no control-plane endpoint has this path")
                .problem(SchemaProblem.problem(SchemaProblem.Kind.OTHER, "is not a MockServer REST API path")
                    .location("path")
                    .found(path)
                    .hint(closestPath(path))
                    .build());
            return error.build().toResponse(request, ErrorForm.TEXT);
        }
        Set<String> allowed = operations().get(operationPath);
        if (allowed.contains(method.toUpperCase(Locale.ROOT)) || "HEAD".equalsIgnoreCase(method) && allowed.contains("GET")) {
            return null;
        }
        String allow = String.join(", ", allowed);
        return MockServerError.error(ErrorKind.METHOD_NOT_ALLOWED, method.toUpperCase(Locale.ROOT) + " is not allowed for " + operationPath)
            .problem(SchemaProblem.problem(SchemaProblem.Kind.ENUM, "this path accepts " + allow).location("method").found(method).expected(allow)
                .build())
            .build()
            .toResponse(request, ErrorForm.TEXT)
            .withHeader("allow", allow);
    }

    private static String closestPath(String path) {
        List<String> names = new ArrayList<>();
        for (String operation : operations().keySet()) {
            names.add(operation.substring(PATH_PREFIX.length()));
        }
        String closest = RequestErrors.closest(path.substring(PATH_PREFIX.length()), names);
        return closest == null ? "list the endpoints with GET /mockserver/openapi.yaml" : "did you mean " + PATH_PREFIX + closest + "?";
    }

    // the specification's path that path is, as written there with any {name}, or null
    private static String operationPath(String path) {
        if (operations().containsKey(path)) {
            return path;
        }
        for (Map.Entry<Pattern, String> template : templates.entrySet()) {
            if (template.getKey().matcher(path).matches()) {
                return template.getValue();
            }
        }
        return null;
    }

    private static Map<String, Set<String>> operations() {
        if (operations == null) {
            synchronized (ControlPlaneEndpoints.class) {
                if (operations == null) {
                    Map<String, Set<String>> read = read();
                    Map<Pattern, String> readTemplates = new LinkedHashMap<>();
                    for (String path : read.keySet()) {
                        if (path.contains("{")) {
                            readTemplates.put(Pattern.compile(Pattern.quote(path).replaceAll("\\{[^}/]+}", "\\\\E[^/]+\\\\Q")), path);
                        }
                    }
                    templates = readTemplates;
                    operations = read;
                }
            }
        }
        return operations;
    }

    // the paths and methods of the specification, read line by line: a path is indented two spaces, a method four
    private static Map<String, Set<String>> read() {
        Map<String, Set<String>> read = new TreeMap<>();
        try (InputStream spec = ControlPlaneEndpoints.class.getClassLoader().getResourceAsStream(SPEC)) {
            if (spec == null) {
                return read;
            }
            BufferedReader lines = new BufferedReader(new InputStreamReader(spec, StandardCharsets.UTF_8));
            boolean inPaths = false;
            String current = null;
            for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                if (!line.startsWith(" ") && !line.isBlank()) {
                    inPaths = line.startsWith("paths:");
                    current = null;
                } else if (inPaths && line.startsWith("  ") && !line.startsWith("   ") && line.endsWith(":")) {
                    String key = line.trim().substring(0, line.trim().length() - 1).replaceAll("^(['\"])(.*)\\1$", "$2");
                    current = key.startsWith("/") ? key : null;
                    if (current != null) {
                        read.computeIfAbsent(current, ignored -> new TreeSet<>());
                    }
                } else if (inPaths && current != null && line.startsWith("    ") && !line.startsWith("     ") && line.endsWith(":")) {
                    String method = line.trim().substring(0, line.trim().length() - 1).toUpperCase(Locale.ROOT);
                    if (HTTP_METHODS.contains(method)) {
                        read.get(current).add(method);
                    }
                }
            }
        } catch (Exception unreadable) {
            // with no specification every /mockserver path is answered as before
            return new TreeMap<>();
        }
        read.values().removeIf(Set::isEmpty);
        return read;
    }
}
