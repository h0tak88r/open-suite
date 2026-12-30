package opensuite.mcp;

import opensuite.comparer.Diff;
import opensuite.comparer.SemanticDiff;
import opensuite.core.HttpMessage;
import opensuite.core.Json;
import opensuite.core.JsonValue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What one response has that another has not, in few words: the status, the headers, and the body by its JSON fields, or by its lines
 * when it is other text. An agent that compares two answers is shown this instead of both of them whole.
 */
final class McpChanges {
    /** Larger than this, a body is said to differ and not how. */
    private static final int MOST_COMPARED = 2 * 1024 * 1024;
    /** The most of one value that is shown, in characters. */
    static final int MOST_SHOWN = 300;

    /** One part that differs. A null side does not have it. */
    record Change(String part, String name, String first, String second) {
        String json() {
            return "{\"part\":" + Json.quote(part) + ",\"name\":" + Json.quote(name) + ",\"first\":" + side(first) + ",\"second\":" + side(second) + "}";
        }

        private static String side(String value) {
            if (value == null) return "null";
            return Json.quote(value.length() <= MOST_SHOWN ? value : value.substring(0, MOST_SHOWN) + "... (" + (value.length() - MOST_SHOWN) + " more characters)");
        }
    }

    final boolean sameStatus, sameBody;
    private final List<Change> changes = new ArrayList<>();

    /** Takes out what is not to be shown. Done before anything is compared: a value cut short or split up is no longer found. */
    private final java.util.function.UnaryOperator<String> hide;

    private McpChanges(HttpMessage first, HttpMessage second, java.util.function.UnaryOperator<String> hide) {
        this.hide = hide;
        sameStatus = first.statusCode() == second.statusCode();
        List<Change> headers = new ArrayList<>();
        List<SemanticDiff.Row> rows = SemanticDiff.compare(headers(first), headers(second));
        if (rows != null) for (SemanticDiff.Row r : rows) {
            if (r.part().equals("Body")) continue;   // told below, by what is in it
            Change c = new Change(r.part(), r.name(), r.left().isEmpty() ? null : r.left(), r.right().isEmpty() ? null : r.right());
            if (r.part().equals("Status")) changes.add(c); else headers.add(c);
        }
        int before = changes.size();
        body(first, second);
        sameBody = changes.size() == before;
        changes.addAll(headers);   // last: a date or a request number differs in every answer
    }

    static McpChanges of(HttpMessage first, HttpMessage second, java.util.function.UnaryOperator<String> hide) { return new McpChanges(first, second, hide); }

    private byte[] headers(HttpMessage m) {
        return hide.apply(opensuite.core.Bytes.str(java.util.Arrays.copyOf(m.raw(), m.bodyOffset()))).getBytes(StandardCharsets.ISO_8859_1);
    }

    /** The differences as fields of an answer: whether status and body are the same, the first of the changes, and how many more there are. */
    String fields(int most) {
        List<Change> shown = changes.subList(0, Math.min(most, changes.size()));
        return "\"sameStatus\":" + sameStatus + ",\"sameBody\":" + sameBody + ",\"changes\":["
                + String.join(",", shown.stream().map(Change::json).toList()) + "],\"moreChanges\":" + (changes.size() - shown.size());
    }

    private void body(HttpMessage first, HttpMessage second) {
        byte[] a = McpContent.bytes(first), b = McpContent.bytes(second);
        if (java.util.Arrays.equals(a, b)) return;
        String left = McpContent.text(first), right = McpContent.text(second);
        if (left == null || right == null || a.length > MOST_COMPARED || b.length > MOST_COMPARED || a.length == 0 || b.length == 0) {
            changes.add(new Change("Body", "", a.length + " bytes", b.length + " bytes"));
            return;
        }
        left = hide.apply(left);
        right = hide.apply(right);
        JsonValue one = json(left), two = json(right);
        if (one != null && two != null) { fields("", one, two); return; }
        lines(left, right);
    }

    /** The text as a JSON object or array, or null when it is not one. */
    private static JsonValue json(String text) {
        String t = text.strip();
        if (!t.startsWith("{") && !t.startsWith("[")) return null;
        try { return JsonValue.parse(t); } catch (RuntimeException | StackOverflowError e) { return null; }
    }

    private void fields(String at, JsonValue a, JsonValue b) {
        if (a != null && b != null) {
            if (a.isObject() && b.isObject()) {
                Set<String> keys = new LinkedHashSet<>(a.keys());
                keys.addAll(b.keys());
                for (String k : keys) fields(at.isEmpty() ? k : at + "." + k, a.get(k), b.get(k));
                return;
            }
            if (a.isArray() && b.isArray()) {
                List<JsonValue> x = a.asArray(), y = b.asArray();
                if (x.size() != y.size()) changes.add(new Change("Body", at + "[]", x.size() + " items", y.size() + " items"));
                for (int i = 0; i < Math.max(x.size(), y.size()); i++)
                    fields(at + "[" + i + "]", i < x.size() ? x.get(i) : null, i < y.size() ? y.get(i) : null);
                return;
            }
            if (a.kind() == b.kind() && a.asString().equals(b.asString())) return;
        }
        changes.add(new Change("Body", at, value(a), value(b)));
    }

    private static String value(JsonValue v) { return v == null ? null : v.isString() ? v.asString() : v.raw(); }

    private void lines(String left, String right) {
        int line = 1;
        for (Diff.Block block : Diff.lines(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8))) {
            String l = utf8(block.left()), r = utf8(block.right());
            if (block.kind() != Diff.Kind.SAME) changes.add(new Change("Body", "line " + line, l.isEmpty() ? null : l, r.isEmpty() ? null : r));
            line += (int) l.chars().filter(c -> c == '\n').count();
        }
    }

    /** Diff reads and gives bytes as characters, one for one; this makes them text again. */
    private static String utf8(String bytes) { return new String(bytes.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8); }
}
