using System.Text.Json;

namespace Opngw.Sdk.Tests;

/// <summary>Caller tokens against the vectors shared by every SDK (testdata/identity/vectors.json).</summary>
public class CallerIdentityTests
{
    private static readonly string Identity = Path.Combine(SdkTests.FindRepositoryRoot(), "testdata", "identity");

    private static readonly Lazy<JsonDocument> Vectors = new(() =>
        JsonDocument.Parse(File.ReadAllText(Path.Combine(Identity, "vectors.json"))));

    private static JsonElement Root => Vectors.Value.RootElement;

    private static long Now => Root.GetProperty("now").GetInt64();

    private static Func<DateTimeOffset> Clock(long unix) => () => DateTimeOffset.FromUnixTimeSeconds(unix);

    private static CallerIdentity Receiver(JsonElement? c = null)
    {
        var env = new Dictionary<string, string?> { ["OPNGW_CALLERS"] = Root.GetProperty("callers").GetString() };
        var now = Now;
        if (c is { } e)
        {
            if (e.TryGetProperty("callers", out var callers))
            {
                env["OPNGW_CALLERS"] = callers.GetString();
            }
            if (e.TryGetProperty("unset_callers", out var unset) && unset.GetBoolean())
            {
                env.Remove("OPNGW_CALLERS");
            }
            if (e.TryGetProperty("now", out var n))
            {
                now = n.GetInt64();
            }
        }
        return new CallerIdentity(new CallerIdentityOptions
        {
            Dir = Path.Combine(Identity, Root.GetProperty("receiver").GetString()!),
            Now = Clock(now),
            Environment = env,
        });
    }

    private static void Expect(Func<Caller> verify, string expect, string? caller)
    {
        if (expect == "ok")
        {
            var got = verify();
            if (caller is not null)
            {
                Assert.Equal(caller, got.Id);
            }
            return;
        }
        var e = Assert.ThrowsAny<OpngwException>(() => verify());
        Assert.Equal(expect, e.Code);
        if (expect == "unauthorized")
        {
            Assert.IsType<RejectedException>(e);
        }
    }

    public static TheoryData<string> CaseNames()
    {
        var names = new TheoryData<string>();
        foreach (var c in Root.GetProperty("cases").EnumerateArray())
        {
            names.Add(c.GetProperty("name").GetString()!);
        }
        return names;
    }

    [Theory]
    [MemberData(nameof(CaseNames))]
    public void Vector(string name)
    {
        var c = Root.GetProperty("cases").EnumerateArray().First(x => x.GetProperty("name").GetString() == name);
        var receiver = Receiver(c);
        var token = c.GetProperty("token").GetString()!;
        var caller = c.TryGetProperty("caller", out var cl) ? cl.GetString() : null;
        Expect(() => receiver.Verify(token), c.GetProperty("expect").GetString()!, caller);
        if (c.TryGetProperty("repeat", out var repeat) && repeat.GetBoolean())
        {
            Expect(() => receiver.Verify(token), "unauthorized", null);
        }
    }

    private static CallerIdentity Signer(long now, Dictionary<string, string?>? env = null) => new(new CallerIdentityOptions
    {
        Dir = Path.Combine(Identity, "api"),
        Now = Clock(now),
        Environment = env ?? [],
    });

    [Fact]
    public void Sign_and_verify_round_trip()
    {
        var app = Root.GetProperty("application").GetString()!;
        var signer = Signer(Now);
        var token = signer.Token("pay");
        var receiver = Receiver();
        var got = receiver.Verify(token);
        Assert.Equal(new Caller($"spiffe://opngw/component/{app}/production/api", app, "production", "api"), got);
        Assert.Throws<RejectedException>(() => receiver.Verify(token));

        token = signer.Token($"spiffe://opngw/component/{app}/production/pay");
        var parsed = CallerIdentity.ParseAuthorization(CallerIdentity.Authorization(token));
        Assert.Equal(token, parsed);
        receiver.Verify(parsed!);
        Assert.EndsWith("/api", signer.Id, StringComparison.Ordinal);
    }

    [Fact]
    public void Refuses_to_sign_past_the_certificate_or_for_a_bad_audience()
    {
        Assert.Throws<ConfigurationException>(() => Signer(Now + (200L * 365 * 86400)).Token("pay"));
        foreach (var bad in new[] { "", "a/b", "spiffe://opngw/component/x/y" })
        {
            var e = Assert.Throws<ConfigurationException>(() => Signer(Now).Token(bad));
            Assert.Equal("invalid", e.Code);
        }
        var other = Signer(Now, new() { ["OPNGW_APPLICATION"] = "app", ["OPNGW_ENVIRONMENT"] = "staging" });
        var token = other.Token("pay");
        var refused = Assert.Throws<RejectedException>(() => Receiver().Verify(token));
        Assert.Contains("another component", refused.Message, StringComparison.Ordinal);
    }

    [Theory]
    [InlineData("Opngw-Identity abc", "abc")]
    [InlineData("opngw-identity   abc", "abc")]
    [InlineData(" OPNGW-IDENTITY abc ", "abc")]
    [InlineData("Bearer abc", null)]
    [InlineData("Opngw-Identity", null)]
    [InlineData("Opngw-Identity a b", null)]
    public void Parses_the_authorization_header(string value, string? token)
    {
        Assert.Equal(token, CallerIdentity.ParseAuthorization(value));
    }

    [Fact]
    public void Parses_callers()
    {
        Assert.Null(CallerIdentity.ParseCallers(""));
        Assert.Equal(2, CallerIdentity.ParseCallers("""{"version":1,"callers":["a/","b"]}""")!.Count);
        foreach (var bad in new[] { """{"version":2,"callers":[]}""", "[", """{"callers":[1]}""" })
        {
            Assert.Equal("invalid", Assert.Throws<ConfigurationException>(() => CallerIdentity.ParseCallers(bad)).Code);
        }
        Assert.Equal("Opngw-Identity", CallerIdentity.AuthorizationScheme);
        Assert.Equal("opngw-identity", CallerIdentity.MetadataKey);
    }

    [Fact]
    public void Reads_the_files_again_when_they_change()
    {
        var dir = Directory.CreateTempSubdirectory("opngw-identity").FullName;
        try
        {
            void Copy(string from)
            {
                foreach (var n in new[] { "tls.crt", "tls.key", "ca.pem" })
                {
                    File.Copy(Path.Combine(Identity, from, n), Path.Combine(dir, n), true);
                }
            }
            Copy("api");
            var signer = new CallerIdentity(new CallerIdentityOptions { Dir = dir, Now = Clock(Now), Environment = new Dictionary<string, string?>() });
            Assert.EndsWith("/api", signer.Id, StringComparison.Ordinal);
            Copy("pay");
            var later = DateTime.UtcNow.AddMinutes(1);
            foreach (var n in new[] { "tls.crt", "tls.key", "ca.pem" })
            {
                File.SetLastWriteTimeUtc(Path.Combine(dir, n), later);
            }
            Assert.EndsWith("/pay", signer.Id, StringComparison.Ordinal);
        }
        finally
        {
            Directory.Delete(dir, true);
        }
    }
}
