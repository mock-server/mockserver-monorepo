using System.Linq;
using System.Runtime.CompilerServices;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;

namespace MockServer.Client.Models;

/// <summary>
/// <see cref="System.Text.Json"/> converter that lets <see cref="HttpRequest"/>'s matcher maps
/// (<see cref="HttpRequest.HeaderMatchers"/> and friends) stand in for their plain-string
/// counterparts under the SAME wire key.
/// </summary>
/// <remarks>
/// A header, query parameter, cookie or path-parameter value whose first character is <c>'!'</c> or
/// <c>'?'</c> is a marker the server strips when reading, so <c>Headers["X"] = ["!foo"]</c> asks for
/// "X is anything but foo", not "X is !foo". A <see cref="MatcherValue"/> keeps the text and the flags
/// apart and escapes to the object form only when the plain form would be misread; a date-time matcher
/// (<c>{"after":"now -1 hours"}</c>) is always an object, so it always lands in the matcher map. This converter is
/// the sibling-aware serialisation that the additive matcher maps need: a per-property converter
/// cannot consult a sibling field to decide whether to override the plain map.
/// <para>
/// It is registered on the client's <see cref="JsonSerializerOptions"/> (not via a type attribute) so
/// it can default-serialise the rest of the request through a recursion-free copy of those options,
/// keeping every other field byte-identical to the plain model without re-listing it here.
/// </para>
/// <para>
/// The escape is symmetric: the read half decodes both wire forms, so retrieving an expectation that
/// carries an escaped value — written by this client, a MockServer, or another client — round-trips.
/// A field whose values all survive the plain form is mirrored into the plain map (matcher map left
/// null), so ordinary traffic decodes exactly as before. An object-form <c>path</c> or <c>method</c>,
/// which this model types as a plain string, is flattened to its plain string when that reads back the
/// same; it is recorded as a residual gap in the round-trip fidelity ledger.
/// </para>
/// <para>
/// Any other value the typed properties cannot hold is left out of them and sent back as it came, where it
/// came from, unless the typed value is set by then: an object-form <c>path</c>, <c>method</c>,
/// <c>clientIp</c>, client-certificate or JWT field (a schema matcher, a literal starting with <c>!</c>, a
/// typo); a list-form <c>headers</c>, <c>queryStringParameters</c>, <c>cookies</c> or <c>pathParameters</c>;
/// and an entry of one of those that the matcher maps cannot hold, such as the <c>parameterStyle</c> form.
/// </para>
/// </remarks>
public sealed class HttpRequestConverter : JsonConverter<HttpRequest>
{
    // A recursion-free copy of the caller's options with THIS converter removed, so the "rest" of the
    // request can be (de)serialised the default way. Cached per options instance — there are only a
    // handful in a process — because a fresh JsonSerializerOptions defeats System.Text.Json's metadata
    // cache and is slow to build.
    private static readonly ConditionalWeakTable<JsonSerializerOptions, JsonSerializerOptions> InnerOptionsCache = new();

    private JsonSerializerOptions Inner(JsonSerializerOptions options) =>
        InnerOptionsCache.GetValue(options, source =>
        {
            var copy = new JsonSerializerOptions(source);
            for (var i = copy.Converters.Count - 1; i >= 0; i--)
            {
                if (copy.Converters[i] is HttpRequestConverter)
                {
                    copy.Converters.RemoveAt(i);
                }
            }
            return copy;
        });

    public override void Write(Utf8JsonWriter writer, HttpRequest value, JsonSerializerOptions options)
    {
        var node = JsonSerializer.SerializeToNode(value, Inner(options))!.AsObject();

        // A non-empty matcher map REPLACES the plain map that default serialisation already emitted (if
        // any) under the same key. Empty/null matcher maps leave the plain field untouched.
        ReplaceWithMatchers(node, "headers", value.HeaderMatchers, options);
        ReplaceWithMatchers(node, "queryStringParameters", value.QueryStringParameterMatchers, options);
        ReplaceWithMatchers(node, "cookies", value.CookieMatchers, options);
        ReplaceWithMatchers(node, "pathParameters", value.PathParameterMatchers, options);

        AddKeyMatchStyle(node, "headers", value.HeaderKeyMatchStyle?.ToString() ?? value.UnknownHeaderKeyMatchStyle);
        AddKeyMatchStyle(node, "queryStringParameters",
            value.QueryStringParameterKeyMatchStyle?.ToString() ?? value.UnknownQueryStringParameterKeyMatchStyle);
        AddKeyMatchStyle(node, "pathParameters",
            value.PathParameterKeyMatchStyle?.ToString() ?? value.UnknownPathParameterKeyMatchStyle);

        // Conditional and anyOf branches go back through this converter so their own matcher maps survive.
        WriteBranch(node, "if", value.If, options);
        WriteBranch(node, "then", value.Then, options);
        WriteBranch(node, "else", value.Else, options);
        if (value.AnyOf is not null)
        {
            node["anyOf"] = JsonSerializer.SerializeToNode(value.AnyOf, options);
        }

        if (value.KeptValues is not null)
        {
            foreach (var (path, raw) in value.KeptValues)
            {
                Restore(node, path, raw);
            }
        }

        // A matcher map or key-match style can add its key after the unknown fields; put those last again.
        if (value.UnknownFields is not null)
        {
            foreach (var key in value.UnknownFields.Keys)
            {
                if (node.TryGetPropertyValue(key, out var unknown))
                {
                    node.Remove(key);
                    node[key] = unknown;
                }
            }
        }

        node.WriteTo(writer, options);
    }

    // A value the model could not hold goes back where it came from, unless the typed value was written there (it
    // wins) or its parent object was not written at all (the user cleared it).
    private static void Restore(JsonObject node, string[] path, JsonElement raw)
    {
        var parent = node;
        for (var i = 0; i < path.Length - 1; i++)
        {
            if (parent[path[i]] is not JsonObject child)
            {
                return;
            }
            parent = child;
        }
        var key = path[path.Length - 1];
        if (!parent.ContainsKey(key))
        {
            parent[key] = JsonNode.Parse(raw.GetRawText());
        }
    }

    private static void ReplaceWithMatchers<TMap>(JsonObject node, string key, TMap? matchers, JsonSerializerOptions options)
        where TMap : class
    {
        switch (matchers)
        {
            case Dictionary<string, List<MatcherValue>> multi when multi.Count > 0:
                node[key] = JsonSerializer.SerializeToNode(multi, options);
                break;
            case Dictionary<string, MatcherValue> single when single.Count > 0:
                node[key] = JsonSerializer.SerializeToNode(single, options);
                break;
        }
    }

    private const string KeyMatchStyleKey = "keyMatchStyle";

    // The style is an entry inside the field's object form, beside the name -> values entries.
    private static void AddKeyMatchStyle(JsonObject node, string key, string? style)
    {
        if (style is null)
        {
            return;
        }
        if (node[key] is not JsonObject field)
        {
            field = new JsonObject();
            node[key] = field;
        }
        field[KeyMatchStyleKey] = style;
    }

    // Removes a string keyMatchStyle entry so it is never read as a name. A value this client does not
    // know is returned as raw text, to be sent back verbatim. A non-string value is left in place and decodes
    // as it did before the style was modelled.
    private static (KeyMatchStyle? Style, string? Unknown) TakeKeyMatchStyle(JsonNode? field)
    {
        if (field is not JsonObject obj
            || obj[KeyMatchStyleKey] is not JsonValue value
            || !value.TryGetValue<string>(out var name))
        {
            return (null, null);
        }
        obj.Remove(KeyMatchStyleKey);
        return name switch
        {
            nameof(KeyMatchStyle.MATCHING_KEY) => (KeyMatchStyle.MATCHING_KEY, null),
            nameof(KeyMatchStyle.SUB_SET) => (KeyMatchStyle.SUB_SET, null),
            _ => (null, name),
        };
    }

    private static void WriteBranch(JsonObject node, string key, HttpRequest? branch, JsonSerializerOptions options)
    {
        if (branch is not null)
        {
            node[key] = JsonSerializer.SerializeToNode(branch, options);
        }
    }

    public override HttpRequest Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options)
    {
        if (JsonNode.Parse(ref reader) is not JsonObject node)
        {
            throw new JsonException("Expected a JSON object for httpRequest");
        }

        // Detach the matcher-capable object-map fields so the default deserialisation below does not
        // choke on an object-form value in a string-typed field. A non-object (e.g. array) form is left
        // in place and decodes exactly as it did before (which for this model means it is unsupported).
        // JSON this model cannot hold is taken out here and put back on write: a list-form field, a
        // keyToMultiValue entry in a form the maps cannot hold (parameterStyle, a kept matcher object), and an
        // object-form value in a string-typed field.
        var kept = new List<(string[] Path, JsonElement Value)>();
        foreach (var field in new[] { "headers", "queryStringParameters", "cookies", "pathParameters" })
        {
            if (node[field] is JsonArray)
            {
                Take(node, field, kept, field);
            }
        }
        var headers = DetachObject(node, "headers");
        var query = DetachObject(node, "queryStringParameters");
        var cookies = DetachObject(node, "cookies");
        var headerKeyMatchStyle = TakeKeyMatchStyle(headers);
        var queryKeyMatchStyle = TakeKeyMatchStyle(query);
        TakeUnheldEntries(headers, "headers", kept);
        TakeUnheldEntries(query, "queryStringParameters", kept);
        // pathParameters is left in place: it deserialises into List<JsonElement>, which round-trips the
        // nottable and date-time object forms AND the schema-matcher form ({"schema":{...}}) losslessly.
        // Its string keyMatchStyle entry is taken out first, as a string is not a List<JsonElement>.
        var pathKeyMatchStyle = node.TryGetPropertyValue("pathParameters", out var pathParameters)
            ? TakeKeyMatchStyle(pathParameters)
            : (null, null);
        if (pathParameters is JsonObject pathParameterEntries)
        {
            // each entry must be a list to fit List<JsonElement>
            foreach (var name in pathParameterEntries.Where(e => e.Value is not JsonArray).Select(e => e.Key).ToList())
            {
                Take(pathParameterEntries, name, kept, "pathParameters", name);
            }
        }

        // path/method are plain strings on this model; an object-form (nottable) value whose plain string reads
        // back the same is flattened to it, so the rest of the request still decodes. Any other object is kept.
        FlattenScalar(node, "path", kept);
        FlattenScalar(node, "method", kept);
        TakeObject(node, "clientIp", kept, "clientIp");
        if (node["clientCertificate"] is JsonObject certificate)
        {
            foreach (var key in new[] { "subject", "issuer", "fingerprintSha256" })
            {
                TakeObject(certificate, key, kept, "clientCertificate", key);
            }
        }
        if (node["jwt"] is JsonObject jwt)
        {
            foreach (var key in new[] { "issuer", "audience", "algorithm" })
            {
                TakeObject(jwt, key, kept, "jwt", key);
            }
            if (jwt["claims"] is JsonObject claims)
            {
                foreach (var name in claims.Where(e => e.Value is JsonObject).Select(e => e.Key).ToList())
                {
                    Take(claims, name, kept, "jwt", "claims", name);
                }
            }
        }

        // Conditional and anyOf branches are read back through this converter (recursively), so a branch's
        // object-form matcher values decode as they do at the top level.
        var ifBranch = DetachObject(node, "if");
        var thenBranch = DetachObject(node, "then");
        var elseBranch = DetachObject(node, "else");
        JsonNode? anyOfBranches = null;
        if (node.TryGetPropertyValue("anyOf", out var anyOf) && anyOf is JsonArray)
        {
            node.Remove("anyOf");
            anyOfBranches = anyOf;
        }

        var request = node.Deserialize<HttpRequest>(Inner(options))!;
        request.KeptValues = kept.Count > 0 ? kept : null;

        request.If = ifBranch?.Deserialize<HttpRequest>(options) ?? request.If;
        request.Then = thenBranch?.Deserialize<HttpRequest>(options) ?? request.Then;
        request.Else = elseBranch?.Deserialize<HttpRequest>(options) ?? request.Else;
        request.AnyOf = anyOfBranches?.Deserialize<List<HttpRequest>>(options) ?? request.AnyOf;

        DecodeMulti(headers, options, plain => request.Headers = plain, matchers => request.HeaderMatchers = matchers);
        DecodeMulti(query, options, plain => request.QueryStringParameters = plain, matchers => request.QueryStringParameterMatchers = matchers);
        DecodeSingle(cookies, options, plain => request.Cookies = plain, matchers => request.CookieMatchers = matchers);
        (request.HeaderKeyMatchStyle, request.UnknownHeaderKeyMatchStyle) = headerKeyMatchStyle;
        (request.QueryStringParameterKeyMatchStyle, request.UnknownQueryStringParameterKeyMatchStyle) = queryKeyMatchStyle;
        (request.PathParameterKeyMatchStyle, request.UnknownPathParameterKeyMatchStyle) = pathKeyMatchStyle;

        return request;
    }

    private static JsonNode? DetachObject(JsonObject node, string key)
    {
        if (node.TryGetPropertyValue(key, out var value) && value is JsonObject)
        {
            node.Remove(key);
            return value;
        }
        return null;
    }

    private static void FlattenScalar(JsonObject node, string key, List<(string[] Path, JsonElement Value)> kept)
    {
        if (node.TryGetPropertyValue(key, out var value) && value is JsonObject obj)
        {
            var matcher = obj.Deserialize<MatcherValue>();
            if (matcher.Raw is not null || matcher.IsAmbiguous())
            {
                Take(node, key, kept, key);
                return;
            }
            node[key] = JsonValue.Create(matcher.Serialise());
        }
    }

    private static void Take(JsonObject parent, string key, List<(string[] Path, JsonElement Value)> kept, params string[] path)
    {
        var value = parent[key];
        parent.Remove(key);
        using var doc = JsonDocument.Parse(value?.ToJsonString() ?? "null");
        kept.Add((path, doc.RootElement.Clone()));
    }

    private static void TakeObject(JsonObject parent, string key, List<(string[] Path, JsonElement Value)> kept, params string[] path)
    {
        if (parent[key] is JsonObject)
        {
            Take(parent, key, kept, path);
        }
    }

    // A keyToMultiValue entry that is an object the matcher maps cannot hold as one list element.
    private static void TakeUnheldEntries(JsonNode? field, string name, List<(string[] Path, JsonElement Value)> kept)
    {
        if (field is not JsonObject entries)
        {
            return;
        }
        foreach (var key in entries.Where(e => e.Value is JsonObject obj && obj.Deserialize<MatcherValue>().Raw is not null)
                     .Select(e => e.Key).ToList())
        {
            Take(entries, key, kept, name, key);
        }
    }

    private static void DecodeMulti(
        JsonNode? raw,
        JsonSerializerOptions options,
        Action<Dictionary<string, List<string>>> setPlain,
        Action<Dictionary<string, List<MatcherValue>>> setMatchers)
    {
        if (raw is not JsonObject obj)
        {
            return;
        }

        var decoded = new Dictionary<string, List<MatcherValue>>();
        var needsMatchers = false;
        foreach (var entry in obj)
        {
            var values = new List<MatcherValue>();
            if (entry.Value is JsonArray array)
            {
                foreach (var element in array)
                {
                    var matcher = element is null ? MatcherValue.Null : element.Deserialize<MatcherValue>(options);
                    values.Add(matcher);
                    needsMatchers |= matcher.IsAmbiguous();
                }
            }
            else if (entry.Value is not null)
            {
                var matcher = entry.Value.Deserialize<MatcherValue>(options);
                values.Add(matcher);
                needsMatchers |= matcher.IsAmbiguous();
            }
            decoded[entry.Key] = values;
        }

        if (needsMatchers)
        {
            setMatchers(decoded);
            return;
        }

        // Every value survives the plain form: mirror into the plain map so plain-form traffic decodes
        // exactly as it always did and re-serialises byte-identically.
        setPlain(decoded.ToDictionary(kv => kv.Key, kv => kv.Value.Select(v => v.Serialise()).ToList()));
    }

    private static void DecodeSingle(
        JsonNode? raw,
        JsonSerializerOptions options,
        Action<Dictionary<string, string>> setPlain,
        Action<Dictionary<string, MatcherValue>> setMatchers)
    {
        if (raw is not JsonObject obj)
        {
            return;
        }

        var decoded = new Dictionary<string, MatcherValue>();
        var needsMatchers = false;
        foreach (var entry in obj)
        {
            var matcher = entry.Value is null ? MatcherValue.Null : entry.Value.Deserialize<MatcherValue>(options);
            decoded[entry.Key] = matcher;
            needsMatchers |= matcher.IsAmbiguous();
        }

        if (needsMatchers)
        {
            setMatchers(decoded);
            return;
        }

        setPlain(decoded.ToDictionary(kv => kv.Key, kv => kv.Value.Serialise()));
    }
}
