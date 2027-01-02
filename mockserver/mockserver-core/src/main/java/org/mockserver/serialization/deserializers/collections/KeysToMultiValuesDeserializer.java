package org.mockserver.serialization.deserializers.collections;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.Headers;
import org.mockserver.model.KeyMatchStyle;
import org.mockserver.model.KeysToMultiValues;
import org.mockserver.model.NottableSchemaString;
import org.mockserver.model.NottableString;
import org.mockserver.model.ParameterStyle;

import java.io.IOException;
import java.util.List;

import static org.mockserver.model.NottableString.string;
import static org.slf4j.event.Level.WARN;

/**
 * @author jamesdbloom
 */
public abstract class KeysToMultiValuesDeserializer<T extends KeysToMultiValues<?, ?>> extends StdDeserializer<T> {

    private static final long serialVersionUID = 1L;

    /**
     * Set, for the duration of one request matcher, to a list that collects each value with nothing to match on, such
     * as {@code {"not": true}}: that value matches no value, as {@code "!"} does, and whether a request can still match
     * is decided once the whole matcher is read. Where it is not set, such a value is refused.
     */
    public static final String VALUELESS_VALUES = "org.mockserver.valuelessValues";

    /**
     * Set to {@code TRUE} while a request matcher nested in another, such as an {@code anyOf} member or an {@code if},
     * {@code then} or {@code else}, is read: another branch can still match, so nothing in it is refused for having
     * nothing to match on.
     */
    public static final String NESTED_REQUEST_MATCHER = "org.mockserver.nestedRequestMatcher";

    public record ValuelessValue(KeysToMultiValues<?, ?> entries, NottableString key, int index, boolean anotherValue, String location) {
    }

    KeysToMultiValuesDeserializer(Class<T> valueClass) {
        super(valueClass);
    }

    public abstract T build();

    @Override
    public T deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        if (p.isExpectedStartArrayToken()) {
            return deserializeArray(p, ctxt, p.getParsingContext());
        } else if (p.isExpectedStartObjectToken()) {
            return deserializeObject(p, ctxt, p.getParsingContext());
        } else {
            return null;
        }
    }

    private T deserializeObject(JsonParser jsonParser, DeserializationContext ctxt, JsonStreamContext collection) throws IOException {
        T entries = build();
        NottableString key = string("");
        while (true) {
            JsonToken token = jsonParser.nextToken();
            switch (token) {
                case FIELD_NAME:
                    key = string(jsonParser.getText());
                    if ("keyMatchStyle".equals(key.getValue())) {
                        jsonParser.nextToken();
                        entries.withKeyMatchStyle(ctxt.readValue(jsonParser, KeyMatchStyle.class));
                    }
                    break;
                case START_OBJECT:
                    // parse parameterStyle and value
                    jsonParser.nextToken();
                    ParameterStyle parameterStyle = ParameterStyle.FORM_EXPLODED;
                    NottableString[] values = null;
                    while (token != JsonToken.END_OBJECT) {
                        String fieldName = jsonParser.currentName();
                        if ("values".equals(fieldName)) {
                            jsonParser.nextToken();
                            values = requireEachValue(entries, key, ctxt.readValue(jsonParser, NottableString[].class), ctxt, collection);
                        } else if ("parameterStyle".equals(fieldName)) {
                            jsonParser.nextToken();
                            parameterStyle = ctxt.readValue(jsonParser, ParameterStyle.class);
                        }
                        token = jsonParser.nextToken();
                    }
                    entries.withEntry(key.withStyle(parameterStyle), values);
                    break;
                case START_ARRAY:
                    entries.withEntry(key, requireEachValue(entries, key, ctxt.readValue(jsonParser, NottableString[].class), ctxt, collection));
                    break;
                case VALUE_STRING:
                    entries.withEntry(key, ctxt.readValue(jsonParser, NottableString.class));
                    break;
                case END_OBJECT:
                    return entries;
                default:
                    throw new RuntimeException("Unexpected token: \"" + token + "\" id: \"" + token.id() + "\" text: \"" + jsonParser.getText());
            }
        }
    }

    private T deserializeArray(JsonParser jsonParser, DeserializationContext ctxt, JsonStreamContext collection) throws IOException {
        T entries = build();
        NottableString key = string("");
        NottableString[] values = null;
        int entry = 0;
        while (true) {
            JsonToken token = jsonParser.nextToken();
            switch (token) {
                case START_ARRAY:
                    values = ctxt.readValue(jsonParser, NottableString[].class);
                    break;
                case END_ARRAY:
                    return entries;
                case START_OBJECT:
                    if (key != null) {
                        key = null;
                        entry++;
                    } else {
                        key = ctxt.readValue(jsonParser, NottableString.class);
                    }
                    values = null;
                    break;
                case END_OBJECT:
                    key = nameOrRefuse(key, noun(entries) + " " + entry + " name", collection, entry - 1, ctxt);
                    entries.withEntry(key, requireEachValue(entries, key, values, ctxt, collection));
                    break;
                case FIELD_NAME:
                    break;
                case VALUE_STRING:
                    key = ctxt.readValue(jsonParser, NottableString.class);
                    break;
                default:
                    throw new RuntimeException("Unexpected token: \"" + token + "\" id: \"" + token.id() + "\" text: \"" + jsonParser.getText());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static NottableString[] requireEachValue(KeysToMultiValues<?, ?> entries, NottableString key, NottableString[] values, DeserializationContext ctxt, JsonStreamContext collection) {
        if (values != null) {
            List<ValuelessValue> valueless = (List<ValuelessValue>) ctxt.getAttribute(VALUELESS_VALUES);
            boolean anotherValue = false;
            for (NottableString value : values) {
                anotherValue |= value != null;
            }
            for (int i = 0; i < values.length; i++) {
                if (values[i] == null) {
                    String location = NothingToMatchOn.location(collection, ctxt) + NothingToMatchOn.key(key) + "[" + i + "]";
                    if (valueless == null) {
                        throw NothingToMatchOn.refused(location, noun(entries) + " \"" + key.getValue() + "\" value " + (i + 1), "");
                    }
                    valueless.add(new ValuelessValue(entries, key, i + 1, anotherValue, location));
                    values[i] = NottableString.not("");
                }
            }
        }
        return values;
    }

    /**
     * A name with nothing to match on, such as {@code {"not": true}}, is refused, unless the request matcher is nested
     * in another; there it is kept as a schema no name can match, {@code {"type": "string", "minLength": 1, "maxLength": 0}}.
     */
    public static NottableString nameOrRefuse(NottableString name, String where, JsonStreamContext collection, int entry, DeserializationContext ctxt) {
        if (name != null) {
            return name;
        }
        String location = NothingToMatchOn.location(collection, ctxt) + "[" + entry + "].name";
        if (!Boolean.TRUE.equals(ctxt.getAttribute(NESTED_REQUEST_MATCHER))) {
            throw NothingToMatchOn.refused(location, where, "");
        }
        new MockServerLogger().logEvent(new LogEntry().setLogLevel(WARN).setMessageFormat("a name with nothing to match on, such as {\"not\": true}, matches no name:{}").setArguments(location));
        return NottableSchemaString.schemaString("{\"type\": \"string\", \"minLength\": 1, \"maxLength\": 0}");
    }

    public static void warnMatchesNoValue(String where) {
        new MockServerLogger().logEvent(new LogEntry().setLogLevel(WARN).setMessageFormat("a value with nothing to match on, such as {\"not\": true}, matches no value, as \"!\" does:{}").setArguments(where));
    }

    private static String noun(KeysToMultiValues<?, ?> entries) {
        return entries instanceof Headers ? "header" : "parameter";
    }
}
