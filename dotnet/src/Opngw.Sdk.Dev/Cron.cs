using System.Globalization;

namespace Opngw.Sdk.Dev;

/// <summary>A cron expression as opngw evaluates it (opngw ADR-0087): five fields (minute hour
/// day-of-month month day-of-week) with <c>*</c>, numbers, lists, ranges and steps; day of week 0
/// and 7 are Sunday; when both day fields are restricted, either matches; in UTC.</summary>
public sealed class Cron : IEquatable<Cron>
{
    private static readonly (int Lo, int Hi)[] Bounds = [(0, 59), (0, 23), (1, 31), (1, 12), (0, 7)];

    private readonly ulong _minute;
    private readonly ulong _hour;
    private readonly ulong _dom;
    private readonly ulong _month;
    private readonly ulong _dow;
    private readonly bool _domRestricted;
    private readonly bool _dowRestricted;

    private Cron(string expression, ulong[] sets, bool domRestricted, bool dowRestricted)
    {
        Expression = expression;
        _minute = sets[0];
        _hour = sets[1];
        _dom = sets[2];
        _month = sets[3];
        _dow = (sets[4] & (1UL << 7)) != 0 ? sets[4] | 1UL : sets[4];
        _domRestricted = domRestricted;
        _dowRestricted = dowRestricted;
    }

    /// <summary>The expression as it was given.</summary>
    public string Expression { get; }

    /// <summary>Parses a cron expression; throws <see cref="FormatException"/> when it is not one.</summary>
    public static Cron Parse(string expression)
    {
        ArgumentNullException.ThrowIfNull(expression);
        var fields = expression.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries);
        if (fields.Length != 5)
        {
            throw new FormatException($"dev: cron \"{expression}\": five fields (minute hour day-of-month month day-of-week)");
        }
        var sets = new ulong[5];
        for (var i = 0; i < 5; i++)
        {
            try
            {
                sets[i] = Field(fields[i], Bounds[i].Lo, Bounds[i].Hi);
            }
            catch (FormatException error)
            {
                throw new FormatException($"dev: cron \"{expression}\": {error.Message}", error);
            }
        }
        return new Cron(expression, sets, fields[2] != "*", fields[4] != "*");
    }

    /// <summary>Parses a cron expression; <see langword="false"/> when it is not one.</summary>
    public static bool TryParse(string expression, out Cron? cron)
    {
        try
        {
            cron = Parse(expression);
            return true;
        }
        catch (FormatException)
        {
            cron = null;
            return false;
        }
    }

    private static int Number(string text, string what)
    {
        if (text.Length == 0 || text.Length > 9 || !text.All(char.IsAsciiDigit))
        {
            throw new FormatException(what);
        }
        return int.Parse(text, NumberStyles.None, CultureInfo.InvariantCulture);
    }

    private static ulong Field(string field, int lo, int hi)
    {
        ulong set = 0;
        foreach (var part in field.Split(','))
        {
            var range = part;
            var step = 1;
            var hasStep = false;
            var slash = part.IndexOf('/', StringComparison.Ordinal);
            if (slash >= 0)
            {
                range = part[..slash];
                step = Number(part[(slash + 1)..], $"bad step in \"{part}\"");
                if (step < 1)
                {
                    throw new FormatException($"bad step in \"{part}\"");
                }
                hasStep = true;
            }
            var from = lo;
            var to = hi;
            if (range == "*")
            {
                // every value
            }
            else if (range.Contains('-', StringComparison.Ordinal))
            {
                var dash = range.IndexOf('-', StringComparison.Ordinal);
                var bad = $"bad range \"{range}\"";
                from = Number(range[..dash], bad);
                to = Number(range[(dash + 1)..], bad);
                if (from > to)
                {
                    throw new FormatException(bad);
                }
            }
            else
            {
                from = Number(range, $"bad value \"{range}\"");
                to = hasStep ? hi : from;
            }
            if (from < lo || to > hi)
            {
                throw new FormatException($"\"{part}\" is outside {lo}-{hi}");
            }
            for (var v = from; v <= to; v += step)
            {
                set |= 1UL << v;
            }
        }
        return set;
    }

    /// <summary>Whether the minute of <paramref name="time"/> (in UTC) is a fire of the expression.</summary>
    public bool Matches(DateTimeOffset time) => Matches(time.UtcDateTime);

    private bool Matches(DateTime t) =>
        (_minute & (1UL << t.Minute)) != 0
        && (_hour & (1UL << t.Hour)) != 0
        && (_month & (1UL << t.Month)) != 0
        && DayMatches(t);

    private bool DayMatches(DateTime t)
    {
        var d = (_dom & (1UL << t.Day)) != 0;
        var w = (_dow & (1UL << (int)t.DayOfWeek)) != 0;
        return _domRestricted && _dowRestricted ? d || w : d && w;
    }

    /// <summary>The first fire after <paramref name="time"/> (at the start of its minute), within
    /// five years; <see langword="null"/> when there is none.</summary>
    public DateTimeOffset? Next(DateTimeOffset time)
    {
        var u = time.UtcDateTime;
        var m = new DateTime(u.Year, u.Month, u.Day, u.Hour, u.Minute, 0, DateTimeKind.Utc).AddMinutes(1);
        var end = m.AddYears(5);
        while (m < end)
        {
            if ((_month & (1UL << m.Month)) == 0)
            {
                m = new DateTime(m.Year, m.Month, 1, 0, 0, 0, DateTimeKind.Utc).AddMonths(1);
                continue;
            }
            if (!DayMatches(m))
            {
                m = m.Date.AddDays(1);
                continue;
            }
            if (Matches(m))
            {
                return new DateTimeOffset(m);
            }
            if ((_hour & (1UL << m.Hour)) == 0)
            {
                m = new DateTime(m.Year, m.Month, m.Day, m.Hour, 0, 0, DateTimeKind.Utc).AddHours(1);
                continue;
            }
            m = m.AddMinutes(1);
        }
        return null;
    }

    /// <inheritdoc/>
    public bool Equals(Cron? other) => other is not null && other.Expression == Expression;

    /// <inheritdoc/>
    public override bool Equals(object? obj) => Equals(obj as Cron);

    /// <inheritdoc/>
    public override int GetHashCode() => StringComparer.Ordinal.GetHashCode(Expression);

    /// <inheritdoc/>
    public override string ToString() => Expression;
}
