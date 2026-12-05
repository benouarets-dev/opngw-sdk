using System.Text.Json;

namespace Opngw.Sdk.Tests;

public class SdkTests
{
    [Fact]
    public void Version_matches_the_TypeScript_package()
    {
        var root = FindRepositoryRoot();
        using var package = JsonDocument.Parse(File.ReadAllText(Path.Combine(root, "js", "sdk", "package.json")));
        Assert.Equal(Sdk.Version, package.RootElement.GetProperty("version").GetString());
    }

    internal static string FindRepositoryRoot()
    {
        var dir = new DirectoryInfo(AppContext.BaseDirectory);
        while (dir is not null && !File.Exists(Path.Combine(dir.FullName, "parity.toml")))
        {
            dir = dir.Parent;
        }
        return dir?.FullName ?? throw new InvalidOperationException("parity.toml not found above the test binaries");
    }
}
