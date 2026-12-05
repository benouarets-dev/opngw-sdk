using System.Text.RegularExpressions;

namespace Opngw.Sdk;

/// <summary>Splits SQL text at top-level semicolons for <see cref="Sqlite.ExecAsync"/>: quotes
/// (<c>'…'</c>, <c>"…"</c>, <c>`…`</c>, <c>[…]</c>), comments and dollar-quoted bodies
/// (<c>$tag$…$tag$</c>) are skipped; parts with only whitespace and comments are dropped; a
/// comment before a statement stays in its text. Trigger bodies with inner semicolons are not
/// split correctly (as in every SDK): send those with Prepare.</summary>
internal static partial class SqlSplitter
{
    [GeneratedRegex(@"\G\$([A-Za-z_][A-Za-z0-9_]*)?\$")]
    private static partial Regex DollarTag();

    internal static List<string> Split(string text)
    {
        var parts = new List<string>();
        int start = 0, i = 0;
        var meaningful = false;
        void Push(int end)
        {
            var statement = text[start..end].Trim();
            if (meaningful && statement.Length > 0)
            {
                parts.Add(statement);
            }
            meaningful = false;
        }
        while (i < text.Length)
        {
            var c = text[i];
            var next = i + 1 < text.Length ? text[i + 1] : '\0';
            if (c == '-' && next == '-')
            {
                var nl = text.IndexOf('\n', i);
                i = nl >= 0 ? nl + 1 : text.Length;
                continue;
            }
            if (c == '/' && next == '*')
            {
                var end = text.IndexOf("*/", i + 2, StringComparison.Ordinal);
                i = end >= 0 ? end + 2 : text.Length;
                continue;
            }
            if (c is '\'' or '"' or '`' or '[')
            {
                var closing = c == '[' ? ']' : c;
                var j = i + 1;
                while (j < text.Length)
                {
                    if (text[j] == closing)
                    {
                        if (closing != ']' && j + 1 < text.Length && text[j + 1] == closing)
                        {
                            j += 2;
                            continue;
                        }
                        break;
                    }
                    j++;
                }
                meaningful = true;
                i = j + 1;
                continue;
            }
            if (c == '$')
            {
                var tag = DollarTag().Match(text, i);
                if (tag.Success)
                {
                    meaningful = true;
                    var end = text.IndexOf(tag.Value, i + tag.Length, StringComparison.Ordinal);
                    i = end >= 0 ? end + tag.Length : text.Length;
                    continue;
                }
            }
            if (c == ';')
            {
                Push(i);
                start = i + 1;
                i++;
                continue;
            }
            if (!char.IsWhiteSpace(c))
            {
                meaningful = true;
            }
            i++;
        }
        Push(Math.Min(i, text.Length));
        return parts;
    }
}
