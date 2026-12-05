using System.Net;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

/// <summary>X-Opngw-Identity verification against the vectors shared by every SDK (testdata/identity.json).</summary>
public class IdentityTests
{
    private static readonly Lazy<JsonDocument> Vectors = new(() =>
        JsonDocument.Parse(File.ReadAllText(Path.Combine(SdkTests.FindRepositoryRoot(), "testdata", "identity.json"))));

    private static JsonElement Root => Vectors.Value.RootElement;

    private static StaticIdentityKeys Keys => StaticIdentityKeys.FromJson(Root.GetProperty("jwks").GetRawText());

    public static TheoryData<string> CaseNames()
    {
        var names = new TheoryData<string>();
        foreach (var c in Root.GetProperty("cases").EnumerateArray())
        {
            names.Add(c.GetProperty("name").GetString()!);
        }
        return names;
    }

    private static JsonElement Case(string name) =>
        Root.GetProperty("cases").EnumerateArray().First(c => c.GetProperty("name").GetString() == name);

    [Theory]
    [MemberData(nameof(CaseNames))]
    public async Task Vectors_verify_as_expected(string name)
    {
        var c = Case(name);
        var options = new VerifyIdentityOptions
        {
            Keys = Keys,
            Audience = Root.GetProperty("audience").GetString()!,
            Now = DateTimeOffset.FromUnixTimeSeconds(c.GetProperty("now").GetInt64()),
        };
        var token = c.GetProperty("token").GetString();
        var expect = c.GetProperty("expect").GetString();
        if (expect != "ok")
        {
            var error = await Assert.ThrowsAsync<IdentityException>(() => Identity.VerifyAsync(token, options));
            Assert.Equal(expect, error.Reason);
            return;
        }
        var got = await Identity.VerifyAsync(token, options);
        if (!c.TryGetProperty("identity", out var want))
        {
            return;
        }
        foreach (var field in want.EnumerateObject())
        {
            object? actual = field.Name switch
            {
                "subject" => got.Subject,
                "auth_method" => got.AuthMethod,
                "tenant" => got.Tenant,
                "issuer" => got.Issuer,
                "organization" => got.Organization,
                "key_id" => got.KeyId,
                "client_id" => got.ClientId,
                "token_id" => got.TokenId,
                "request_id" => got.RequestId,
                "scopes" => string.Join(",", got.Scopes),
                "permissions" => string.Join(",", got.Permissions),
                _ => throw new InvalidOperationException($"unknown field {field.Name}"),
            };
            var expected = field.Value.ValueKind == JsonValueKind.Array
                ? string.Join(",", field.Value.EnumerateArray().Select(v => v.GetString()))
                : field.Value.GetString();
            Assert.Equal(expected, actual);
        }
    }

    [Fact]
    public async Task A_missing_header_is_missing()
    {
        var options = new VerifyIdentityOptions { Keys = new StaticIdentityKeys([]), Audience = "a" };
        Assert.Equal("missing", (await Assert.ThrowsAsync<IdentityException>(() => Identity.VerifyAsync(null, options))).Reason);
        Assert.Equal("missing", (await Assert.ThrowsAsync<IdentityException>(() => Identity.VerifyAsync("  ", options))).Reason);
        Assert.Equal("X-Opngw-Identity", Identity.Header);
        Assert.Equal(TimeSpan.FromSeconds(5), Identity.DefaultLeeway);
    }

    [Fact]
    public async Task A_larger_leeway_accepts_an_expired_token()
    {
        var c = Case("expired");
        var options = new VerifyIdentityOptions
        {
            Keys = Keys,
            Audience = Root.GetProperty("audience").GetString()!,
            Now = DateTimeOffset.FromUnixTimeSeconds(c.GetProperty("now").GetInt64()),
            Leeway = TimeSpan.FromSeconds(10),
        };
        Assert.Equal("key:k_123", (await Identity.VerifyAsync(c.GetProperty("token").GetString(), options)).Subject);
    }

    private sealed class JwksHandler : HttpMessageHandler
    {
        public int Fetches;
        public string Body = """{"keys": []}""";

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            Interlocked.Increment(ref Fetches);
            Assert.Equal("application/json", request.Headers.Accept.ToString());
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(Body) });
        }
    }

    [Fact]
    public async Task Remote_keys_refetch_for_unknown_ids_at_most_every_refresh_gap()
    {
        using var handler = new JwksHandler();
        using var client = new HttpClient(handler);
        using var keys = new RemoteIdentityKeys("https://gw.example/jwks", client) { RefreshGap = TimeSpan.FromHours(1) };
        var ok = Root.GetProperty("cases")[0];
        var options = new VerifyIdentityOptions
        {
            Keys = keys,
            Audience = Root.GetProperty("audience").GetString()!,
            Now = DateTimeOffset.FromUnixTimeSeconds(ok.GetProperty("now").GetInt64()),
        };
        var token = ok.GetProperty("token").GetString();
        Assert.Equal("unknown_key", (await Assert.ThrowsAsync<IdentityException>(() => Identity.VerifyAsync(token, options))).Reason);
        handler.Body = Root.GetProperty("jwks").GetRawText();
        Assert.Equal("unknown_key", (await Assert.ThrowsAsync<IdentityException>(() => Identity.VerifyAsync(token, options))).Reason);
        Assert.Equal(1, handler.Fetches);
        keys.RefreshGap = TimeSpan.Zero;
        Assert.Equal("key:k_123", (await Identity.VerifyAsync(token, options)).Subject);
        Assert.Equal(2, handler.Fetches);
        // Within the TTL the set is not fetched again.
        await Identity.VerifyAsync(token, options);
        Assert.Equal(2, handler.Fetches);
    }

    [Fact]
    public async Task Concurrent_callers_share_one_fetch()
    {
        using var handler = new JwksHandler { Body = Root.GetProperty("jwks").GetRawText() };
        using var client = new HttpClient(handler);
        using var keys = new RemoteIdentityKeys("https://gw.example/jwks", client);
        await Task.WhenAll(Enumerable.Range(0, 16).Select(_ => Task.Run(async () => await keys.GetKeysAsync(false))));
        Assert.Equal(1, handler.Fetches);
    }

    [Fact]
    public void Ed25519_checks_the_rfc_8032_test_vector()
    {
        // RFC 8032 §7.1, TEST 2 (one-byte message 0x72).
        var key = Convert.FromHexString("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c");
        var signature = Convert.FromHexString(
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00");
        Assert.True(Ed25519.Verify(key, [0x72], signature));
        Assert.False(Ed25519.Verify(key, [0x73], signature));
        signature[63] ^= 0x10;
        Assert.False(Ed25519.Verify(key, [0x72], signature));
        Assert.False(Ed25519.Verify(key.AsSpan(0, 31), [0x72], signature));
    }
}
