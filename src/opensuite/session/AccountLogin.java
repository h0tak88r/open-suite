package opensuite.session;

import opensuite.core.HttpMessage;
import opensuite.core.HttpService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The login of one test account at one site: the headers that say who is asking. A request can then be sent as that account, and as
 * another, to see what each is given. An account has one for each site it is logged in to, and none of them goes to any other site.
 *
 * @param host    the site's host, or "*." and a domain for every host below it
 * @param headers the login headers by name, with their values
 */
public record AccountLogin(String account, String host, int port, boolean secure, Map<String, String> headers, long saved) {

    /** The headers taken as a login when a request is saved as one, besides any that are named. */
    private static final List<String> USUAL = List.of("Cookie", "Authorization", "X-CSRF-Token", "X-XSRF-Token", "X-Auth-Token", "X-Access-Token", "X-Session-Token");

    /** Shorter than this, a cookie's value is a preference or a flag, not something to keep out of sight. */
    private static final int SHORTEST_SECRET = 12;

    public AccountLogin {
        account = account == null ? "" : account.strip();
        if (!account.matches("[A-Za-z0-9][A-Za-z0-9 _.@+-]{0,39}")) throw new IllegalArgumentException("An account's name is 1 to 40 letters, digits, spaces and _ . @ + -");
        host = host == null ? "" : host.strip().toLowerCase(Locale.ROOT);
        String bare = host.startsWith("*.") ? host.substring(2) : host;
        if (bare.isEmpty() || bare.contains("*") || bare.chars().anyMatch(c -> Character.isWhitespace(c) || c == '/' || c == '@') || port < 1 || port > 65535)
            throw new IllegalArgumentException("A site is written as https://app.example.com, or https://*.example.com for every host below it.");
        if (host.startsWith("*.") && (CookieDomains.publicSuffix(bare) || CookieDomains.address(bare)))
            throw new IllegalArgumentException("*." + bare + " covers sites of other owners.");
        if (headers == null || headers.isEmpty()) throw new IllegalArgumentException("A login needs at least one header, such as Cookie or Authorization.");
        for (var h : headers.entrySet())
            if (!h.getKey().matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+") || h.getValue().isBlank() || h.getValue().chars().anyMatch(c -> c == '\r' || c == '\n' || c == 0)
                    || h.getKey().equalsIgnoreCase("Host") || h.getKey().equalsIgnoreCase("Content-Length") || h.getKey().equalsIgnoreCase("Transfer-Encoding"))
                throw new IllegalArgumentException("Not a login header: " + h.getKey());
        headers = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }

    /** A login for a site written as an address, such as https://app.example.com. */
    public static AccountLogin at(String account, String site, Map<String, String> headers) {
        var m = java.util.regex.Pattern.compile("(?i)(https?)://([^/:\\s]+|\\[[0-9a-f:.]+])(?::(\\d{1,5}))?/?").matcher(site == null ? "" : site.strip());
        if (!m.matches()) throw new IllegalArgumentException("A site is written as https://app.example.com, or https://*.example.com for every host below it.");
        boolean secure = m.group(1).equalsIgnoreCase("https");
        String host = m.group(2).startsWith("[") ? m.group(2).substring(1, m.group(2).length() - 1) : m.group(2);
        return new AccountLogin(account, host, m.group(3) != null ? Integer.parseInt(m.group(3)) : secure ? 443 : 80, secure, headers, System.currentTimeMillis());
    }

    /** The login a request carries, for the site it went to: its usual login headers, or those named. */
    public static AccountLogin of(String account, HttpService service, HttpMessage request, List<String> named) {
        Map<String, String> found = new LinkedHashMap<>();
        for (String name : named == null || named.isEmpty() ? USUAL : named) {
            String value = request.header(name);
            if (value != null && !value.isBlank()) found.put(name, value.strip());
            else if (named != null && !named.isEmpty()) throw new IllegalArgumentException("That request has no " + name + " header.");
        }
        if (found.isEmpty()) throw new IllegalArgumentException("That request carries no login: it has none of " + String.join(", ", USUAL) + ".");
        return new AccountLogin(account, service.host(), service.port(), service.secure(), found, System.currentTimeMillis());
    }

    /** Whether a request carries a login that {@link #of} would take. */
    public static boolean in(HttpMessage request) {
        return request != null && USUAL.stream().anyMatch(n -> request.header(n) != null && !request.header(n).isBlank());
    }

    /** Whether this login is for this site: the same scheme and port, and its host or one below it. */
    public boolean covers(HttpService service) {
        if (service == null || service.secure() != secure || service.port() != port) return false;
        String asked = service.host().toLowerCase(Locale.ROOT);
        return host.startsWith("*.") ? asked.endsWith(host.substring(1)) && asked.length() > host.length() - 1 : asked.equals(host);
    }

    public String site() {
        return (secure ? "https://" : "http://") + (host.contains(":") ? "[" + host + "]" : host) + (port == (secure ? 443 : 80) ? "" : ":" + port);
    }

    /** The names of the headers that make a login at this site, of whichever account, with the usual ones always among them. */
    public static Set<String> headersAt(HttpService service, List<AccountLogin> logins) {
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        names.addAll(USUAL);
        for (AccountLogin l : logins) if (l.covers(service)) names.addAll(l.headers.keySet());
        return names;
    }

    /** The request with these headers taken out and this login's put in; a null login leaves it logged out. */
    public static HttpMessage as(AccountLogin login, HttpMessage request, Set<String> taken) {
        HttpMessage out = request.copy();
        for (String name : taken) if (out.header(name) != null) out.removeHeader(name);
        if (login != null) login.headers.forEach(out::setHeader);
        return out;
    }

    // ---- what is kept out of an agent's sight ----

    /** One value that gives the account away, and the words that stand for it. */
    public record Secret(String label, String value) {}

    /** The values that log this account in: each cookie long enough to be one, a token without its scheme, and any other header whole. */
    public List<Secret> secrets() {
        List<Secret> out = new ArrayList<>();
        headers.forEach((name, value) -> {
            if (name.equalsIgnoreCase("Cookie")) {
                for (String pair : value.split(";")) {
                    int eq = pair.indexOf('=');
                    String v = eq < 0 ? "" : pair.substring(eq + 1).strip();
                    if (v.length() >= SHORTEST_SECRET) out.add(new Secret(label("cookie " + pair.substring(0, eq).strip()), v));
                }
            } else {
                int space = name.equalsIgnoreCase("Authorization") ? value.indexOf(' ') : -1;
                out.add(new Secret(label(name), value.substring(space + 1).strip()));
            }
        });
        out.removeIf(s -> s.value().length() < 6);
        // A page or an API often gives a cookie's value back without its percent signs.
        for (Secret s : List.copyOf(out)) {
            if (s.value().indexOf('%') < 0) continue;
            try {
                String plain = java.net.URLDecoder.decode(s.value().replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
                if (!plain.equals(s.value()) && plain.length() >= 6) out.add(new Secret(s.label().substring(0, s.label().length() - 1) + ", decoded]", plain));
            } catch (IllegalArgumentException notEncoded) { }
        }
        return out;
    }

    private String label(String what) { return "[login of " + account + ": " + what.replace(']', ')') + "]"; }

    // ---- in a project ----

    /**
     * As plain text values, the way a project holds it. A class of its own would keep a project from opening in a version of Open Suite
     * that does not know it.
     */
    LinkedHashMap<String, String> toMap() {
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        out.put("account", account);
        out.put("host", host);
        out.put("port", String.valueOf(port));
        out.put("secure", String.valueOf(secure));
        out.put("saved", String.valueOf(saved));
        headers.forEach((k, v) -> out.put("header:" + k, v));
        return out;
    }

    /** What {@link #toMap} wrote, or null when it is not that. */
    static AccountLogin fromMap(Map<String, String> m) {
        try {
            Map<String, String> headers = new LinkedHashMap<>();
            m.forEach((k, v) -> { if (k.startsWith("header:")) headers.put(k.substring(7), v); });
            return new AccountLogin(m.get("account"), m.get("host"), Integer.parseInt(m.get("port")), Boolean.parseBoolean(m.get("secure")), headers, Long.parseLong(m.get("saved")));
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override public String toString() { return account + " at " + site() + " (" + String.join(", ", headers.keySet()) + ")"; }
}
