package org.mockserver.serialization.deserializers.collections;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.JsonTokenId;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import org.mockserver.model.Cookies;
import org.mockserver.model.NottableString;

import java.io.IOException;

import static org.mockserver.model.NottableString.string;

/**
 * @author jamesdbloom
 */
public class CookiesDeserializer extends StdDeserializer<Cookies> {

    private static final long serialVersionUID = 1L;

    public CookiesDeserializer() {
        super(Cookies.class);
    }

    @Override
    public Cookies deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        if (p.isExpectedStartArrayToken()) {
            return deserializeArray(p, ctxt, p.getParsingContext());
        } else if (p.isExpectedStartObjectToken()) {
            return deserializeObject(p, ctxt, p.getParsingContext());
        } else {
            return (Cookies) ctxt.handleUnexpectedToken(Cookies.class, p);
        }
    }

    private Cookies deserializeObject(JsonParser jsonParser, DeserializationContext ctxt, JsonStreamContext collection) throws IOException {
        Cookies cookies = new Cookies();
        NottableString key = string("");
        while (true) {
            JsonToken t = jsonParser.nextToken();
            switch (t.id()) {
                case JsonTokenId.ID_FIELD_NAME:
                    key = string(jsonParser.getText());
                    break;
                case JsonTokenId.ID_STRING:
                    cookies.withEntry(key, ctxt.readValue(jsonParser, NottableString.class));
                    break;
                case JsonTokenId.ID_START_OBJECT:
                    cookies.withEntry(key, requireValueOutsideRequestMatcher(key, ctxt.readValue(jsonParser, NottableString.class), ctxt, collection));
                    break;
                case JsonTokenId.ID_END_OBJECT:
                    return cookies;
                default:
                    throw new RuntimeException("Unexpected token: \"" + t + "\" id: \"" + t.id() + "\" text: \"" + jsonParser.getText());
            }
        }
    }

    // a request matcher cookie with nothing to match on matches any value; a cookie to send needs one
    private static NottableString requireValueOutsideRequestMatcher(NottableString key, NottableString value, DeserializationContext ctxt, JsonStreamContext collection) {
        if (value == null && ctxt.getAttribute(KeysToMultiValuesDeserializer.VALUELESS_VALUES) == null) {
            throw NothingToMatchOn.refused(NothingToMatchOn.location(collection, ctxt) + NothingToMatchOn.key(key), "cookie \"" + key.getValue() + "\" value", "");
        }
        return value;
    }

    private Cookies deserializeArray(JsonParser jsonParser, DeserializationContext ctxt, JsonStreamContext collection) throws IOException {
        Cookies headers = new Cookies();
        NottableString key = null;
        NottableString value = null;
        String fieldName = null;
        int entry = 0;
        while (true) {
            JsonToken t = jsonParser.nextToken();
            switch (t.id()) {
                case JsonTokenId.ID_END_ARRAY:
                    return headers;
                case JsonTokenId.ID_START_OBJECT:
                    // Inside an array item, an object under "name"/"value" is the NottableString
                    // object form — the only way to express a name whose first character is a
                    // marker, since the plain-string form has that character stripped on read.
                    // Any other object start is the beginning of the next array item.
                    if ("name".equals(fieldName)) {
                        key = ctxt.readValue(jsonParser, NottableString.class);
                        fieldName = null;
                    } else if ("value".equals(fieldName)) {
                        value = ctxt.readValue(jsonParser, NottableString.class);
                        fieldName = null;
                    } else {
                        key = null;
                        value = null;
                        entry++;
                    }
                    break;
                case JsonTokenId.ID_FIELD_NAME:
                    fieldName = jsonParser.getText();
                    break;
                case JsonTokenId.ID_STRING:
                    if ("name".equals(fieldName)) {
                        key = string(ctxt.readValue(jsonParser, String.class));
                    } else if ("value".equals(fieldName)) {
                        value = ctxt.readValue(jsonParser, NottableString.class);
                    }
                    break;
                case JsonTokenId.ID_END_OBJECT:
                    key = KeysToMultiValuesDeserializer.nameOrRefuse(key, "cookie " + entry + " name", collection, entry - 1, ctxt);
                    headers.withEntry(key, requireValueOutsideRequestMatcher(key, value, ctxt, collection));
                    // reset so the NEXT item's START_OBJECT is recognised as a new item rather
                    // than as an object-form value for this item's last field name
                    fieldName = null;
                    break;
                default:
                    throw new RuntimeException("Unexpected token: \"" + t + "\" id: \"" + t.id() + "\" text: \"" + jsonParser.getText());
            }
        }
    }
}
