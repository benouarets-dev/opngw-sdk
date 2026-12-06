namespace Opngw.Sdk.Dev;

/// <summary>Serves a binding configured with <see cref="BindingConfig.File"/> (SQLite) or
/// <see cref="BindingConfig.Memory"/> (bucket, KV, queue) on a dev runtime of its own, for the life
/// of the process. It is the core's <c>Env.LocalTargets</c>: installed when the dev runtime is first
/// used, or by the core itself when a binding asks for a local target and this assembly is there.</summary>
internal static class LocalTargets
{
    private static readonly object Lock = new();
    private static readonly List<DevRuntime> Running = [];

    static LocalTargets() => Install();

    /// <summary>Makes the core serve local targets through the dev runtime.</summary>
    public static void Install() => Env.LocalTargets ??= Serve;

    /// <summary>Starts a runtime that holds the binding under the same name and returns its URL.</summary>
    public static string Serve(string name, BindingConfig config)
    {
        DevBinding binding;
        if (config.Kind == BindingKind.Sqlite && !string.IsNullOrEmpty(config.File))
        {
            binding = new DevBinding(BindingKind.Sqlite) { File = config.File };
        }
        else if ((config.Kind is BindingKind.Bucket or BindingKind.Kv or BindingKind.Queue) && config.Memory)
        {
            binding = new DevBinding(config.Kind);
        }
        else
        {
            throw new ArgumentException($"dev: a {config.Kind} binding has no local target (file is for sqlite, memory for bucket, kv and queue)");
        }
        var runtime = DevRuntime.Start(new DevRuntimeOptions
        {
            Bindings = new Dictionary<string, DevBinding> { [name] = binding },
        });
        lock (Lock)
        {
            Running.Add(runtime);
        }
        return runtime.Url;
    }
}
