namespace Opngw.Sdk.Dev;

/// <summary>The dev runtime's time: the real clock (<see cref="Real"/>), or a virtual one
/// (<see cref="Virtual"/>) that moves only with <see cref="Set"/> and <see cref="Advance"/>. Safe
/// for concurrent use.</summary>
public sealed class DevClock
{
    private readonly object _lock = new();
    private readonly bool _real;
    private DateTimeOffset _now;

    private DevClock(DateTimeOffset? start)
    {
        _real = start is null;
        _now = start ?? default;
    }

    /// <summary>The wall clock.</summary>
    public static DevClock Real() => new(null);

    /// <summary>A virtual clock that starts at <paramref name="start"/> and moves only when told to.</summary>
    public static DevClock Virtual(DateTimeOffset start) => new(start.ToUniversalTime());

    /// <summary>The clock's time (UTC).</summary>
    public DateTimeOffset Now
    {
        get
        {
            if (_real)
            {
                return DateTimeOffset.UtcNow;
            }
            lock (_lock)
            {
                return _now;
            }
        }
    }

    /// <summary>Whether the clock moves only with <see cref="Set"/> and <see cref="Advance"/>.</summary>
    public bool IsVirtual => !_real;

    /// <summary>Moves a virtual clock to <paramref name="time"/> (never backwards); does nothing to
    /// the real clock.</summary>
    public void Set(DateTimeOffset time)
    {
        if (_real)
        {
            return;
        }
        lock (_lock)
        {
            if (time > _now)
            {
                _now = time.ToUniversalTime();
            }
        }
    }

    /// <summary>Moves a virtual clock by <paramref name="delta"/> (never backwards).</summary>
    public void Advance(TimeSpan delta)
    {
        if (_real)
        {
            return;
        }
        lock (_lock)
        {
            if (delta > TimeSpan.Zero)
            {
                _now += delta;
            }
        }
    }

    /// <inheritdoc/>
    public override string ToString() => _real ? "DevClock(real)" : $"DevClock({Now:O})";
}
