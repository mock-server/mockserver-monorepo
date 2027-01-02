package org.mockserver.serialization;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.mockserver.error.Credentials;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * The refusals a serializer of one document, or of an array of them, gives: each problem says where it is, and none
 * echoes the document or quotes the parser.
 */
final class SerializedEntries {

    private SerializedEntries() {
    }

    static MockServerErrorException empty(String summary, String required) {
        return new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_REQUEST, summary)
            .problem(SchemaProblem.problem(SchemaProblem.Kind.REQUIRED, required + " is required, but the body is empty").build())
            .build());
    }

    static MockServerErrorException emptyArray(String summary, String required) {
        return new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_REQUEST, summary)
            .problem(SchemaProblem.problem(SchemaProblem.Kind.REQUIRED, required + " is required, but the array is empty").build())
            .build());
    }

    static MockServerErrorException notJson(JsonProcessingException notJson) {
        return new MockServerErrorException(MockServerError.malformedJson(notJson));
    }

    static MockServerErrorException rejected(String summary, SchemaProblemReport report, String document) {
        return new MockServerErrorException(MockServerError.rejected(ErrorKind.INVALID_REQUEST, summary, report, document));
    }

    // the schema accepted the document but it could not be read
    static MockServerErrorException unreadable(String summary, Throwable throwable, String document) {
        return new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_REQUEST, summary)
            .problem(SchemaProblem.problem(SchemaProblem.Kind.OTHER, "it could not be read" + ExpectationSerializer.rootCauseMessage(throwable)).build())
            .credentials(Credentials.in(document))
            .build());
    }

    // the entries of a body that is one document or an array of them; a body that is not JSON says where it stops being JSON
    static List<String> split(JsonArraySerializer jsonArraySerializer, String json) {
        try {
            return jsonArraySerializer.splitJSONArray(json);
        } catch (IllegalArgumentException notJson) {
            if (notJson.getCause() instanceof JsonProcessingException) {
                throw notJson((JsonProcessingException) notJson.getCause());
            }
            throw notJson;
        }
    }

    /**
     * Each entry read by {@code read}; when any is refused, one refusal with every entry's problems, located in the
     * array ({@code $[1].path}) when the body was an array.
     */
    static <T> List<T> each(List<String> entries, boolean array, String summary, Function<String, T> read) {
        List<T> values = new ArrayList<>();
        List<SchemaProblem> problems = new ArrayList<>();
        int i = 0;
        for (; i < entries.size() && problems.size() < MockServerError.MAX_PROBLEMS; i++) {
            try {
                values.add(read.apply(entries.get(i)));
            } catch (MockServerErrorException invalid) {
                if (entries.size() == 1 || invalid.getError().getProblems().isEmpty()) {
                    throw invalid;
                }
                for (SchemaProblem problem : invalid.getError().getProblems()) {
                    problems.add(array ? locatedInArray(problem, i) : problem);
                }
            }
        }
        if (!problems.isEmpty()) {
            int notChecked = entries.size() - i;
            MockServerError.Builder refusal = MockServerError.error(ErrorKind.INVALID_REQUEST, summary).problems(problems);
            if (notChecked > 0) {
                refusal.fix("correct these and send the request again; the last " + notChecked + " entries were not checked");
            }
            throw new MockServerErrorException(refusal.build());
        }
        return values;
    }

    // a problem of entry i of an array, located in the array: $.path becomes $[i].path
    static SchemaProblem locatedInArray(SchemaProblem problem, int i) {
        String location = problem.getLocation();
        String pointer = problem.getPointer();
        return problem.toBuilder()
            .location(location == null ? "$[" + i + "]" : location.startsWith("$") ? "$[" + i + "]" + location.substring(1) : location)
            .pointer(pointer == null ? "/" + i : pointer.startsWith("/") || pointer.isEmpty() ? "/" + i + pointer : pointer)
            .build();
    }
}
