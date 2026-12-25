package org.mockserver.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.mockserver.matchers.TimeToLive;
import org.mockserver.model.BinaryRequestDefinition;
import org.mockserver.model.DnsRequestDefinition;
import org.mockserver.model.OpenAPIDefinition;
import org.mockserver.model.RequestDefinition;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.model.ExpectationDTO;

import java.util.Objects;
import java.util.Set;

/**
 * Decides whether an upsert by id changes the stored expectation. {@link Expectation#equals} and the model equality
 * under it are the matching equality, and leave out fields that only shape the definition, such as a parameter's
 * {@code style} or a collection's {@code keyMatchStyle}. This compares the written form too, the JSON the control
 * plane writes for {@code retrieve}, so every field a user can set takes part, including fields added later.
 * Control plane only: it serialises both expectations, and is never called while matching a request.
 * <p>
 * An update that gives no {@code timeToLive.endDate} leaves the stored expiry out of the comparison, so re-sending an
 * expectation unchanged keeps its expiry; an update that gives one changes it.
 * <p>
 * A request whose {@code equals} already covers every field it writes is not written: an OpenAPI request carries the
 * whole spec, which writing would re-parse for every operation of an import. For those types a field added later
 * counts only once it is in their {@code equals}; ExpectationDefinitionEqualityTest fails until it is.
 */
public final class ExpectationDefinitionEquality {

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final Comparison UNCHANGED = new Comparison(true, false);
    private static final Comparison REQUEST_CHANGED = new Comparison(false, true);
    // request types with no style or keyMatchStyle, whose equals compares every field they write
    static final Set<Class<? extends RequestDefinition>> EQUALS_COVERS_WRITTEN_REQUEST =
        Set.of(OpenAPIDefinition.class, BinaryRequestDefinition.class, DnsRequestDefinition.class);

    private ExpectationDefinitionEquality() {
    }

    /**
     * @param unchanged      the two expectations are equal and write the same JSON, so the upsert is a no-op
     * @param requestChanged the request definitions differ, by equality or by their written form, so a matcher
     *                       compiled from the stored one must be rebuilt
     */
    public record Comparison(boolean unchanged, boolean requestChanged) {
    }

    public static Comparison compare(Expectation stored, Expectation updated) {
        if (stored == updated) {
            return UNCHANGED;
        }
        if (stored == null || updated == null || !Objects.equals(stored.getHttpRequest(), updated.getHttpRequest())) {
            return REQUEST_CHANGED;
        }
        RequestDefinition request = stored.getHttpRequest();
        boolean writeRequest = request != null && !EQUALS_COVERS_WRITTEN_REQUEST.contains(request.getClass());
        JsonNode storedTree;
        JsonNode updatedTree;
        try {
            storedTree = writtenForm(stored, writeRequest);
            updatedTree = writtenForm(updated, writeRequest);
            if (!givesEndDate(updated) && storedTree.get("timeToLive") instanceof ObjectNode storedTimeToLive) {
                storedTimeToLive.remove("endDate");
            }
        } catch (RuntimeException unserialisable) {
            // an expectation that cannot be written cannot be shown to be unchanged, so the upsert is applied
            return REQUEST_CHANGED;
        }
        boolean requestChanged = !Objects.equals(storedTree.get("httpRequest"), updatedTree.get("httpRequest"));
        return new Comparison(!requestChanged && stored.equals(updated) && storedTree.equals(updatedTree), requestChanged);
    }

    private static boolean givesEndDate(Expectation expectation) {
        TimeToLive timeToLive = expectation.getTimeToLive();
        return timeToLive != null && timeToLive.isEndDateFixed();
    }

    private static JsonNode writtenForm(Expectation expectation, boolean writeRequest) {
        ExpectationDTO dto = new ExpectationDTO(expectation);
        if (!writeRequest) {
            dto.setHttpRequest(null);
        }
        return OBJECT_MAPPER.valueToTree(dto);
    }
}
