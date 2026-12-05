using System.Collections.Concurrent;
using System.Reflection;
using System.Text.Json;

namespace Opngw.Sdk.Objects;

/// <summary>The RPC methods of a class (opngw ADR-0121 §4): its public instance methods that are
/// not the platform's handlers, by their RPC name and by their C# name.</summary>
internal static class RpcMethods
{
    private static readonly ConcurrentDictionary<Type, Dictionary<string, MethodInfo[]>> Cache = new();

    /// <summary>Names that are never RPC methods.</summary>
    private static readonly HashSet<string> Reserved = new(StringComparer.Ordinal)
    {
        "constructor", "fetch", "alarm", "webSocketMessage", "webSocketClose", "webSocketError",
    };

    /// <summary>A C# method's RPC name: without an <c>Async</c> suffix, the first letter
    /// lowercased.</summary>
    internal static string RpcName(string name)
    {
        var bare = name.Length > 5 && name.EndsWith("Async", StringComparison.Ordinal) ? name[..^5] : name;
        return char.ToLowerInvariant(bare[0]) + bare[1..];
    }

    private static Dictionary<string, MethodInfo[]> Of(Type type) => Cache.GetOrAdd(type, t =>
    {
        var byName = new Dictionary<string, List<MethodInfo>>(StringComparer.Ordinal);
        foreach (var method in t.GetMethods(BindingFlags.Public | BindingFlags.Instance))
        {
            var root = method.GetBaseDefinition().DeclaringType;
            if (method.IsSpecialName || method.ContainsGenericParameters || root == typeof(object) || root == typeof(DurableObject)
                || method.Name is "Dispose" or "DisposeAsync")
            {
                continue;
            }
            foreach (var name in new[] { RpcName(method.Name), method.Name }.Distinct(StringComparer.Ordinal))
            {
                if (!byName.TryGetValue(name, out var list))
                {
                    byName[name] = list = [];
                }
                list.Add(method);
            }
        }
        return byName.ToDictionary(e => e.Key, e => e.Value.ToArray(), StringComparer.Ordinal);
    });

    private static ObjectException NotImplemented(string method) =>
        new("TypeError", $"The RPC receiver does not implement the method \"{method}\".");

    /// <summary>Calls an RPC method with the arguments' tagged JSON and returns its result
    /// (<see cref="Undefined"/> for none). The method's exceptions pass through.</summary>
    internal static async Task<object?> CallAsync(DurableObject target, string method, IReadOnlyList<JsonElement> args, CancellationToken cancellationToken)
    {
        if (Reserved.Contains(method) || !Of(target.GetType()).TryGetValue(method, out var candidates))
        {
            throw NotImplemented(method);
        }
        var chosen = candidates.FirstOrDefault(m => Arity(m) == args.Count) ?? candidates[0];
        var parameters = chosen.GetParameters();
        var values = new object?[parameters.Length];
        var next = 0;
        for (var i = 0; i < parameters.Length; i++)
        {
            var p = parameters[i];
            if (p.ParameterType == typeof(CancellationToken))
            {
                values[i] = cancellationToken;
                continue;
            }
            if (i == parameters.Length - 1 && p.ParameterType.IsArray && p.IsDefined(typeof(ParamArrayAttribute)))
            {
                var element = p.ParameterType.GetElementType()!;
                var rest = Array.CreateInstance(element, Math.Max(0, args.Count - next));
                for (var j = 0; next < args.Count; j++, next++)
                {
                    rest.SetValue(Decode(args[next], element, next, method), j);
                }
                values[i] = rest;
                continue;
            }
            if (next < args.Count)
            {
                values[i] = Decode(args[next], p.ParameterType, next, method);
            }
            else if (p.HasDefaultValue)
            {
                values[i] = p.DefaultValue is DBNull or Missing ? Default(p.ParameterType) : p.DefaultValue;
            }
            else
            {
                values[i] = Default(p.ParameterType);
            }
            next++;
        }
        var result = chosen.Invoke(target, BindingFlags.DoNotWrapExceptions, null, values, null);
        return await Await(chosen.ReturnType, result).ConfigureAwait(false);
    }

    private static int Arity(MethodInfo method) =>
        method.GetParameters().Count(p => p.ParameterType != typeof(CancellationToken));

    private static object? Default(Type type) => type.IsValueType ? Activator.CreateInstance(type) : null;

    private static object? Decode(JsonElement value, Type type, int index, string method)
    {
        try
        {
            if (type == typeof(object))
            {
                return RpcValue.Decode(value);
            }
            if (type == typeof(JsonElement))
            {
                return value.Clone();
            }
            return RpcValue.Decode(value, type);
        }
        catch (OpngwException error)
        {
            throw new ObjectException("TypeError", $"argument {index + 1} of {method}: {error.Message}");
        }
    }

    /// <summary>The value of a method's result: tasks are awaited; nothing is
    /// <see cref="Undefined"/>.</summary>
    private static async Task<object?> Await(Type returnType, object? result)
    {
        if (returnType == typeof(void))
        {
            return Undefined.Value;
        }
        if (returnType == typeof(Task))
        {
            await ((Task)result!).ConfigureAwait(false);
            return Undefined.Value;
        }
        if (returnType == typeof(ValueTask))
        {
            await ((ValueTask)result!).ConfigureAwait(false);
            return Undefined.Value;
        }
        if (returnType.IsGenericType && returnType.GetGenericTypeDefinition() == typeof(Task<>))
        {
            var task = (Task)result!;
            await task.ConfigureAwait(false);
            return returnType.GetProperty(nameof(Task<int>.Result))!.GetValue(task);
        }
        if (returnType.IsGenericType && returnType.GetGenericTypeDefinition() == typeof(ValueTask<>))
        {
            var task = (Task)returnType.GetMethod(nameof(ValueTask<int>.AsTask))!.Invoke(result, null)!;
            await task.ConfigureAwait(false);
            return task.GetType().GetProperty(nameof(Task<int>.Result))!.GetValue(task);
        }
        return result;
    }
}
