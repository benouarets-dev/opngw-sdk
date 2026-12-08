namespace Opngw.Sdk.Tests;

public class ComponentsTests
{
    private const string Example = """
        {"version": 1, "extra": true, "components": {
          "api": {"host": "api", "port": 8080, "protocol": "http", "url": "http://api:8080", "weight": 3},
          "rpc": {"host": "rpc", "port": 9090, "protocol": "grpc", "url": "https://rpc:9090", "tls": true},
          "cache": {"host": "cache", "port": 6379, "protocol": "tcp"}}}
        """;

    [Fact]
    public void Parse_reads_http_grpc_and_tcp_entries()
    {
        var all = Components.Parse(Example);
        Assert.Equal(3, all.Count);
        Assert.Equal(new ComponentInfo("api", 8080, "http", "http://api:8080"), all["api"]);
        Assert.Equal(new ComponentInfo("rpc", 9090, "grpc", "https://rpc:9090", Tls: true), all["rpc"]);
        Assert.False(all["api"].Tls);
        Assert.Equal(new ComponentInfo("cache", 6379, "tcp", null), all["cache"]);
        Assert.Equal("rpc:9090", all["rpc"].Address);
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("  ")]
    public void Parse_of_missing_or_empty_text_is_no_components(string? text)
    {
        Assert.Empty(Components.Parse(text));
    }

    [Theory]
    [InlineData("""{"version": 2, "components": {}}""")]
    [InlineData("{not json")]
    public void Parse_refuses_a_newer_version_and_malformed_json(string text)
    {
        var e = Assert.Throws<ConfigurationException>(() => Components.Parse(text));
        Assert.Contains("OPNGW_COMPONENTS", e.Message, StringComparison.Ordinal);
        Assert.Equal("invalid", e.Code);
    }

    [Fact]
    public void Get_reads_the_environment_and_refuses_an_unknown_name()
    {
        var saved = Environment.GetEnvironmentVariable("OPNGW_COMPONENTS");
        try
        {
            Environment.SetEnvironmentVariable("OPNGW_COMPONENTS", null);
            Assert.Empty(Components.FromEnvironment());
            Environment.SetEnvironmentVariable("OPNGW_COMPONENTS", Example);
            Assert.Equal("api:8080", Components.Get("api").Address);
            var e = Assert.Throws<ConfigurationException>(() => Components.Get("nope"));
            Assert.Equal("component_not_found", e.Code);
            Assert.Contains("OPNGW_COMPONENTS", e.Message, StringComparison.Ordinal);
        }
        finally
        {
            Environment.SetEnvironmentVariable("OPNGW_COMPONENTS", saved);
        }
    }
}
