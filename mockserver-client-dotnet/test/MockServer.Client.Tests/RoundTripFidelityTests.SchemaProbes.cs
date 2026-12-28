using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using FluentAssertions;
using Xunit;

namespace MockServer.Client.Tests;

/// <summary>
/// Schema-driven probes over the shared fixtures, walked alongside the server's own expectation schema
/// (mockserver-core model/schema/*.json). The plain round-trip only checks the values a fixture happens to
/// carry, so a server enum value or an array-item property that no fixture sets is never put through the
/// .NET model. Each probe changes one thing in a copy of a fixture and requires the same lossless round-trip:
///  - enum values: every other value the schema allows at each enum the fixture sets;
///  - array-item properties: each property an array item's schema declares but the item leaves out, filled
///    with a value taken from elsewhere in the corpus for the same schema, or a minimal schema value.
/// Diffs the <c>dotnet</c> known-gaps ledger excuses are excused here too.
/// </summary>
public partial class RoundTripFidelityTests
{
    private sealed record Candidate(JsonObject Schema, JsonObject Root);

    private sealed record Probe(string Fixture, string Kind, List<object> Path, JsonNode? Value);

    private sealed class SchemaSet
    {
        public SchemaSet(Dictionary<string, JsonObject> byName) => ByName = byName;

        public Dictionary<string, JsonObject> ByName { get; }

        public Dictionary<JsonObject, JsonNode> Donors { get; } = new(ReferenceEqualityComparer.Instance);
    }

    private static string SchemasDir => Path.Combine(AppContext.BaseDirectory, "schemas");

    // A JSON Schema the user supplies (a JSON_SCHEMA body, a schema matcher) is payload, not client model.
    private const string MetaSchema = "draft-07";

    // A matcher value's object form is one schema branch holding exclusive forms (literal not/value, schema,
    // date-time), so adding a missing property mixes forms; its enums are still probed.
    private const string MatcherValueSchema = "stringOrJsonSchema";

    [Fact]
    public void SchemaProbes_EveryEnumValueAndArrayItemPropertyRoundTrips()
    {
        var schemas = LoadSchemas();
        var gaps = LoadGaps();
        var fixtures = Fixtures().Select(row => (string)row[0]).ToList();
        var corpus = fixtures.ToDictionary(f => f, f => JsonNode.Parse(File.ReadAllText(Path.Combine(FixturesDir, f)))!);

        // The first pass only gathers donor values, so a probe can borrow one from any fixture.
        var probes = new List<Probe>();
        for (var pass = 0; pass < 2; pass++)
        {
            probes.Clear();
            foreach (var name in fixtures)
            {
                Walk(corpus[name], RootCandidates(schemas), new List<object>(), name, schemas, probes);
            }
        }

        var enumProbes = probes.Count(p => p.Kind == "enum");
        var itemProbes = probes.Count - enumProbes;
        enumProbes.Should().BeGreaterThan(50, "the walk must reach the corpus's enum fields");
        itemProbes.Should().BeGreaterThan(10, "the walk must reach array items that leave properties out");

        var failures = new SortedSet<string>(StringComparer.Ordinal);
        foreach (var probe in probes)
        {
            var copy = corpus[probe.Fixture].DeepClone();
            Apply(copy, probe.Path, probe.Value);
            var unexcused = ComputeDiffs(copy.ToJsonString(), probe.Fixture)
                .Select(StripAdded)
                .Where(p => !Excused(p, gaps))
                .Distinct()
                .ToList();
            if (unexcused.Count > 0)
            {
                failures.Add($"{probe.Fixture}: {probe.Kind} {PathString(probe.Path)} = {probe.Value?.ToJsonString()} -> {string.Join(", ", unexcused)}");
            }
        }

        _output.WriteLine($"schema probes: {enumProbes} enum values, {itemProbes} array-item properties");
        failures.Should().BeEmpty(
            "every value and array-item property the server schema allows must survive the .NET model:\n  {0}",
            string.Join("\n  ", failures));
    }

    // ---------------------------------------------------------------------------------------------
    // Walk: fixture JSON in lockstep with the schema candidates that can describe it
    // ---------------------------------------------------------------------------------------------

    private static void Walk(JsonNode? node, List<Candidate> candidates, List<object> path, string fixture,
        SchemaSet schemas, List<Probe> probes)
    {
        switch (node)
        {
            case JsonObject obj:
            {
                var narrowed = Narrow(candidates, obj);
                foreach (var kv in obj.ToList())
                {
                    var child = Child(narrowed, kv.Key, schemas);
                    if (kv.Value is not null)
                    {
                        foreach (var c in child)
                        {
                            schemas.Donors.TryAdd(c.Schema, kv.Value);
                        }
                    }
                    Walk(kv.Value, child, Append(path, kv.Key), fixture, schemas, probes);
                }
                break;
            }
            case JsonArray arr:
            {
                var items = Items(candidates, schemas);
                for (var i = 0; i < arr.Count; i++)
                {
                    var itemPath = Append(path, i);
                    if (arr[i] is JsonObject item && !items.Any(c => ReferenceEquals(c.Root, schemas.ByName[MatcherValueSchema])))
                    {
                        foreach (var (property, propertyCandidates) in DeclaredProperties(Narrow(items, item), schemas))
                        {
                            if (!item.ContainsKey(property))
                            {
                                probes.Add(new Probe(fixture, "item", Append(itemPath, property),
                                    ValueFor(propertyCandidates, schemas)));
                            }
                        }
                    }
                    Walk(arr[i], items, itemPath, fixture, schemas, probes);
                }
                break;
            }
            case JsonValue value when value.GetValueKind() == JsonValueKind.String:
            {
                var current = value.GetValue<string>();
                var allowed = EnumValues(candidates, current);
                foreach (var other in allowed.Where(v => v != current))
                {
                    probes.Add(new Probe(fixture, "enum", path, JsonValue.Create(other)));
                }
                break;
            }
        }
    }

    /// <summary>The values every candidate enum holding <paramref name="current"/> allows, so each is valid for this slot.</summary>
    private static List<string> EnumValues(List<Candidate> candidates, string current)
    {
        List<string>? allowed = null;
        foreach (var c in candidates)
        {
            if (c.Schema["enum"] is not JsonArray e)
            {
                continue;
            }
            var values = e.OfType<JsonValue>()
                .Where(v => v.GetValueKind() == JsonValueKind.String)
                .Select(v => v.GetValue<string>())
                .ToList();
            if (!values.Contains(current))
            {
                continue;
            }
            allowed = allowed is null ? values : allowed.Intersect(values).ToList();
        }
        return allowed ?? new List<string>();
    }

    /// <summary>The value to probe a missing property with: one seen in the corpus for the same schema, else a minimal one.</summary>
    private static JsonNode? ValueFor(List<Candidate> candidates, SchemaSet schemas)
    {
        foreach (var c in candidates)
        {
            if (schemas.Donors.TryGetValue(c.Schema, out var donor))
            {
                return donor.DeepClone();
            }
        }
        return Synthesize(candidates, schemas, 0);
    }

    private static JsonNode? Synthesize(List<Candidate> candidates, SchemaSet schemas, int depth)
    {
        var typed = candidates.FirstOrDefault(c => c.Schema.ContainsKey("const") || c.Schema.ContainsKey("enum")
                                                   || c.Schema.ContainsKey("type") || c.Schema.ContainsKey("properties"));
        if (typed is null || depth > 6)
        {
            return JsonValue.Create("x");
        }
        var s = typed.Schema;
        if (s["const"] is { } constant)
        {
            return constant.DeepClone();
        }
        if (s["enum"] is JsonArray e && e.Count > 0)
        {
            return e[0]?.DeepClone();
        }
        var type = s["type"] switch
        {
            JsonValue v => v.GetValue<string>(),
            JsonArray a => a.OfType<JsonValue>().Select(v => v.GetValue<string>()).First(t => t != "null"),
            _ => "object"
        };
        switch (type)
        {
            case "string":
                return JsonValue.Create(s["format"]?.GetValue<string>() == "date-time" ? "2026-01-01T00:00:00Z" : "x");
            case "integer":
            case "number":
                return JsonValue.Create(1);
            case "boolean":
                return JsonValue.Create(true);
            case "array":
                var items = Items(new List<Candidate> { typed }, schemas);
                return items.Count == 0 ? new JsonArray() : new JsonArray(Synthesize(items, schemas, depth + 1));
            default:
                var obj = new JsonObject();
                foreach (var required in (s["required"] as JsonArray)?.OfType<JsonValue>().Select(v => v.GetValue<string>()) ?? Enumerable.Empty<string>())
                {
                    obj[required] = Synthesize(Child(new List<Candidate> { typed }, required, schemas), schemas, depth + 1);
                }
                return obj;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Schema navigation ($ref to schema files or local definitions, anyOf/oneOf/allOf flattened)
    // ---------------------------------------------------------------------------------------------

    private static List<Candidate> RootCandidates(SchemaSet schemas)
    {
        var root = schemas.ByName["expectation"];
        return Resolve(root, root, schemas);
    }

    private static List<Candidate> Resolve(JsonNode? spec, JsonObject root, SchemaSet schemas, int depth = 0)
    {
        var result = new List<Candidate>();
        if (spec is not JsonObject s || depth > 20)
        {
            return result;
        }
        if (s["$ref"] is JsonValue r && r.GetValue<string>() is var reference && reference.StartsWith("#/definitions/"))
        {
            var name = reference.Substring("#/definitions/".Length);
            if (name == MetaSchema)
            {
                return result;
            }
            if (schemas.ByName.TryGetValue(name, out var file))
            {
                return Resolve(file, file, schemas, depth + 1);
            }
            if (root["definitions"]?[name] is JsonObject local)
            {
                return Resolve(local, root, schemas, depth + 1);
            }
            return result;
        }
        result.Add(new Candidate(s, root));
        foreach (var combinator in new[] { "anyOf", "oneOf", "allOf" })
        {
            if (s[combinator] is JsonArray branches)
            {
                foreach (var branch in branches)
                {
                    result.AddRange(Resolve(branch, root, schemas, depth + 1));
                }
            }
        }
        return result;
    }

    /// <summary>The candidates an object instance can be: right JSON type, required keys present, discriminator enums met.</summary>
    private static List<Candidate> Narrow(List<Candidate> candidates, JsonObject instance)
    {
        var matching = candidates.Where(c =>
        {
            if (c.Schema["type"] is JsonValue t && t.GetValue<string>() != "object")
            {
                return false;
            }
            if (c.Schema["required"] is JsonArray required
                && required.OfType<JsonValue>().Any(k => !instance.ContainsKey(k.GetValue<string>())))
            {
                return false;
            }
            if (c.Schema["properties"] is JsonObject properties)
            {
                foreach (var kv in properties)
                {
                    if (kv.Value?["enum"] is JsonArray e && instance[kv.Key] is JsonValue v && v.GetValueKind() == JsonValueKind.String
                        && !e.OfType<JsonValue>().Any(x => x.GetValueKind() == JsonValueKind.String && x.GetValue<string>() == v.GetValue<string>()))
                    {
                        return false;
                    }
                }
            }
            return true;
        }).ToList();
        return matching.Count > 0 ? matching : candidates;
    }

    private static List<Candidate> Child(List<Candidate> candidates, string key, SchemaSet schemas)
    {
        var result = new List<Candidate>();
        foreach (var c in candidates)
        {
            if (c.Schema["properties"]?[key] is { } property)
            {
                result.AddRange(Resolve(property, c.Root, schemas));
                continue;
            }
            var matched = false;
            if (c.Schema["patternProperties"] is JsonObject patterns)
            {
                foreach (var kv in patterns.Where(kv => Regex.IsMatch(key, kv.Key)))
                {
                    matched = true;
                    result.AddRange(Resolve(kv.Value, c.Root, schemas));
                }
            }
            if (!matched && c.Schema["additionalProperties"] is JsonObject additional)
            {
                result.AddRange(Resolve(additional, c.Root, schemas));
            }
        }
        return result;
    }

    private static List<Candidate> Items(List<Candidate> candidates, SchemaSet schemas) =>
        candidates.Where(c => c.Schema["items"] is JsonObject)
            .SelectMany(c => Resolve(c.Schema["items"], c.Root, schemas))
            .ToList();

    private static List<(string Property, List<Candidate> Candidates)> DeclaredProperties(List<Candidate> candidates, SchemaSet schemas)
    {
        var result = new List<(string, List<Candidate>)>();
        foreach (var c in candidates)
        {
            if (c.Schema["properties"] is not JsonObject properties)
            {
                continue;
            }
            foreach (var kv in properties)
            {
                if (result.All(r => r.Item1 != kv.Key))
                {
                    result.Add((kv.Key, Resolve(kv.Value, c.Root, schemas)));
                }
            }
        }
        return result;
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private static SchemaSet LoadSchemas()
    {
        var byName = Directory.EnumerateFiles(SchemasDir, "*.json")
            .ToDictionary(f => Path.GetFileNameWithoutExtension(f)!, f => JsonNode.Parse(File.ReadAllText(f))!.AsObject());
        byName.Should().ContainKey("expectation", "the server schemas are copied next to the test assembly");
        return new SchemaSet(byName);
    }

    private static List<object> Append(List<object> path, object segment) => new(path) { segment };

    private static string PathString(List<object> path) => string.Join(".", path);

    private static void Apply(JsonNode root, List<object> path, JsonNode? value)
    {
        var parent = root;
        for (var i = 0; i < path.Count - 1; i++)
        {
            parent = path[i] is int index ? parent.AsArray()[index]! : parent.AsObject()[(string)path[i]]!;
        }
        var last = path[^1];
        if (last is int lastIndex)
        {
            parent.AsArray()[lastIndex] = value;
        }
        else
        {
            parent.AsObject()[(string)last] = value;
        }
    }
}
