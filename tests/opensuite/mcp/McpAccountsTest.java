package opensuite.mcp;

import com.sun.net.httpserver.HttpServer;
import opensuite.core.HttpMessage;
import opensuite.core.HttpService;
import opensuite.core.Json;
import opensuite.core.JsonValue;
import opensuite.core.LogEntry;
import opensuite.session.AccountLogin;
import opensuite.testkit.Expect;
import opensuite.testkit.Harness;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * An agent comparing answers, marking evidence, and sending as test accounts: each account's login goes to its own site and no other,
 * and the agent is never shown its value.
 */
public final class McpAccountsTest {
    private static final String ALICE = "alice-secret-0123456789", BOB = "bob-secret-9876543210", CSRF = "csrf-of-alice-55555";

    /** A shop with two accounts. /order/1 is Alice's and asks who is there; /invoice/1 is hers too and only asks that somebody is. */
    private static final class Shop implements AutoCloseable {
        final HttpServer server;
        final List<String> seen = new CopyOnWriteArrayList<>();

        Shop() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", x -> {
                String cookie = x.getRequestHeaders().getFirst("Cookie"), path = x.getRequestURI().getPath();
                seen.add(x.getRequestMethod() + " " + path + "|" + cookie + "|" + x.getRequestHeaders().getFirst("X-Csrf-Token") + "|" + x.getRequestHeaders().getFirst("If-None-Match"));
                String who = cookie == null ? null : cookie.contains(ALICE) ? "alice" : cookie.contains(BOB) ? "bob" : null;
                int status = who == null ? 401 : path.startsWith("/order/") && !who.equals("alice") ? 403 : 200;
                String body = status == 401 ? "{\"error\":\"login\"}" : status == 403 ? "{\"error\":\"not yours\"}"
                        : path.equals("/me") ? "{\"user\":\"" + who + "\",\"token\":\"" + (who.equals("alice") ? ALICE : BOB) + "\",\"roles\":[\"buyer\"]}"
                        : "{\"id\":1,\"owner\":\"alice\",\"total\":42}";
                byte[] b = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.sendResponseHeaders(status, b.length);
                x.getResponseBody().write(b);
                x.close();
            });
            server.start();
        }

        int port() { return server.getAddress().getPort(); }
        HttpService service() { return new HttpService("127.0.0.1", port(), false); }
        @Override public void close() { server.stop(0); }
    }

    private interface Body { void run(McpRepeaterTest.Bench b, Shop shop) throws Exception; }

    private static void test(String name, Body body) {
        Harness.test(name, () -> {
            try (var b = new McpRepeaterTest.Bench(); Shop shop = new Shop()) { body.run(b, shop); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
    }

    private static int entry(McpRepeaterTest.Bench b, HttpService service, String path, String headers, String response) {
        LogEntry e = new LogEntry("proxy", service, new HttpMessage(("GET " + path + " HTTP/1.1\r\nHost: " + service.host() + "\r\n" + headers + "\r\n").getBytes()));
        if (response != null) e.setResponse(new HttpMessage(response.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        b.ctx.store().add(e);
        return e.number();
    }

    private static void accounts(McpRepeaterTest.Bench b, Shop shop) {
        int alice = entry(b, shop.service(), "/me", "Cookie: sid=" + ALICE + "; lang=en\r\nX-CSRF-Token: " + CSRF + "\r\n", null);
        int bob = entry(b, shop.service(), "/me", "Cookie: sid=" + BOB + "\r\n", null);
        b.ok("save_account", "{\"name\":\"A\",\"historyId\":" + alice + "}");
        b.ok("save_account", "{\"name\":\"B\",\"historyId\":" + bob + "}");
    }

    private static String json(String body) { return "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n\r\n" + body; }

    public void run() {
        Harness.suite("mcp accounts, evidence and compare");

        test("two responses are compared by what differs in them", (b, shop) -> {
            int one = entry(b, shop.service(), "/a", "", json("{\"user\":{\"name\":\"Zoë\",\"id\":1},\"items\":[1,2],\"same\":true}"));
            int two = entry(b, shop.service(), "/a", "", json("{\"user\":{\"name\":\"Bob\",\"id\":1},\"items\":[1,3,4],\"same\":true}").replace("\r\n\r\n", "\r\nX-New: yes\r\n\r\n"));
            JsonValue r = b.ok("compare_responses", "{\"first\":" + one + ",\"second\":" + two + "}");
            Expect.isTrue(r.get("sameStatus").asBoolean() && !r.get("sameBody").asBoolean(), r.raw());
            Expect.equal(r.get("changes").asArray().stream().map(c -> c.get("part").asString() + " " + c.get("name").asString() + " " + c.get("first").asString() + ">" + c.get("second").asString()).toList().toString(),
                    "[Body user.name Zoë>Bob, Body items[] 2 items>3 items, Body items[1] 2>3, Body items[2] null>4, Header X-New null>yes]", "the fields, then the headers");
            r = b.ok("compare_responses", "{\"first\":" + one + ",\"second\":" + two + ",\"maxChanges\":1}");
            Expect.isTrue(r.get("changes").asArray().size() == 1 && r.get("moreChanges").asInt() == 4, "the rest is counted: " + r.raw());
            r = b.ok("compare_responses", "{\"first\":" + one + ",\"second\":" + one + "}");
            Expect.isTrue(r.get("sameBody").asBoolean() && r.get("changes").asArray().isEmpty(), "nothing differs from itself");
            Expect.isTrue(b.asked.isEmpty(), "reading asks nothing");

            int page = entry(b, shop.service(), "/p", "", "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n\r\n<h1>Hi</h1>\n<p>one</p>\n<p>end</p>\n");
            int other = entry(b, shop.service(), "/p", "", "HTTP/1.1 404 Not Found\r\nContent-Type: text/html\r\n\r\n<h1>Hi</h1>\n<p>two</p>\n<p>end</p>\n");
            r = b.ok("compare_responses", "{\"first\":" + page + ",\"second\":" + other + "}");
            Expect.isTrue(!r.get("sameStatus").asBoolean() && r.raw().contains("line 2") && r.raw().contains("<p>two</p>") && !r.raw().contains("end"), "text by its lines: " + r.raw());
            int none = entry(b, shop.service(), "/n", "", null);
            Expect.isTrue(b.refused("compare_responses", "{\"first\":" + page + ",\"second\":" + none + "}").contains("no response"), "one was never answered");
            Expect.isTrue(b.refused("compare_responses", "{\"first\":" + page + ",\"second\":99999999}").contains("99999999"), "one is not there");
        });

        test("an entry is noted, coloured and saved to Organizer, once the person says yes", (b, shop) -> {
            int id = entry(b, shop.service(), "/a", "", json("{}"));
            LogEntry e = b.ctx.store().all().get(0);
            e.setNotes("mine");
            JsonValue r = b.ok("mark_traffic", "{\"id\":" + id + ",\"notes\":\"B reads A's order\",\"highlight\":\"red\",\"organizer\":true}");
            Expect.isTrue(b.question().contains("B reads A's order") && b.question().contains("red") && b.question().contains("Organizer") && b.question().contains("/a"), b.question());
            Expect.equal(e.notes(), "mine\nB reads A's order", "the person's own notes stay");
            Expect.equal(e.highlight(), "red", "coloured");
            var item = b.ctx.organizer().all().get(0);
            Expect.isTrue(item.notes.contains("B reads") && item.response != null && r.get("savedToOrganizer").asBoolean(), "in Organizer with its response");
            Expect.isTrue(b.ok("get_proxy_http_history", "{\"count\":50,\"offset\":0}").raw().contains("\"highlight\":\"red\""), "the history shows the marks");
            b.ok("mark_traffic", "{\"id\":" + id + ",\"highlight\":\"none\"}");
            Expect.equal(e.highlight(), "", "and the colour is taken off again");
            b.refused("mark_traffic", "{\"id\":" + id + ",\"highlight\":\"plaid\"}");
            b.refused("mark_traffic", "{\"id\":" + id + "}");
            b.yes = false;
            b.refused("mark_traffic", "{\"id\":" + id + ",\"notes\":\"no\"}");
            Expect.isTrue(!e.notes().contains("no\n") && !e.notes().endsWith("no"), "a no changes nothing");
        });

        test("one request is sent as A, as B and logged out, and what each got is compared", (b, shop) -> {
            accounts(b, shop);
            int order = entry(b, shop.service(), "/order/1", "Cookie: sid=" + ALICE + "\r\nX-CSRF-Token: " + CSRF + "\r\nIf-None-Match: \"1\"\r\n", null);
            JsonValue r = b.ok("send_as_accounts", "{\"accounts\":[\"A\",\"B\"],\"historyId\":" + order + "}");
            Expect.equal(r.get("results").asArray().stream().map(x -> x.get("account").asString() + x.get("status").asInt()).toList().toString(), "[A200, B403, null401]", r.raw());
            Expect.equal(shop.seen.toString(), "[GET /order/1|sid=" + ALICE + "; lang=en|" + CSRF + "|null, GET /order/1|sid=" + BOB + "|null|null, GET /order/1|null|null|null]",
                    "each with its own login and nothing of another's");
            Expect.isTrue(!r.get("results").at(1).get("comparison").get("sameBody").asBoolean() && "A".equals(r.get("results").at(1).get("comparedWith").asString()), "compared with the first");
            Expect.isTrue(b.question().contains("A (Cookie, X-CSRF-Token), B (Cookie), logged out") && b.question().contains("GET /order/1"), "the person sees who and what: " + b.question());
            Expect.isTrue(!b.question().contains(ALICE), "but no login");
            Expect.equal(b.ctx.store().all().stream().filter(e -> e.notes().startsWith("Sent ")).map(LogEntry::notes).toList().toString(), "[Sent as A, Sent as B, Sent logged out]", "the history says which is which");

            int invoice = entry(b, shop.service(), "/invoice/1", "Cookie: sid=" + ALICE + "\r\n", null);
            r = b.ok("send_as_accounts", "{\"accounts\":[\"A\",\"B\"],\"loggedOut\":false,\"historyId\":" + invoice + "}");
            Expect.isTrue(r.get("results").asArray().size() == 2 && r.get("results").at(1).get("comparison").get("sameBody").asBoolean(), "B is given A's invoice: " + r.raw());
        });

        test("the agent is never shown a login's value, and may still use it at that account's site", (b, shop) -> {
            accounts(b, shop);
            int me = entry(b, shop.service(), "/me", "Cookie: sid=" + ALICE + "\r\n", null);
            JsonValue r = b.ok("send_as_accounts", "{\"accounts\":[\"A\",\"B\"],\"historyId\":" + me + "}");
            String all = r.raw() + b.ok("get_http_traffic", "{\"id\":" + r.get("results").at(0).get("historyId").asInt() + "}").raw() + b.ok("list_accounts", "{}").raw()
                    + b.ok("get_proxy_http_history", "{\"count\":50,\"offset\":0}").raw();
            Expect.isTrue(!all.contains(ALICE) && !all.contains(BOB) && !all.contains(CSRF), "no value: " + all);
            Expect.isTrue(all.contains("[login of A: cookie sid]") && all.contains("[login of B: cookie sid]"), "but which it is: " + all);

            shop.seen.clear();
            String request = Json.quote("GET /me HTTP/1.1\r\nHost: 127.0.0.1\r\nCookie: sid=[login of B: cookie sid]\r\nConnection: close\r\n\r\n");
            r = b.ok("send_http1_request", "{\"content\":" + request + ",\"targetHostname\":\"127.0.0.1\",\"targetPort\":" + shop.port() + ",\"usesHttps\":false}");
            Expect.isTrue(r.get("status").asInt() == 200 && shop.seen.get(0).contains(BOB) && !r.raw().contains(BOB), "sent with the value, answered without: " + r.raw());
            int asked = b.asked.size();
            Expect.isTrue(b.refused("send_http1_request", "{\"content\":" + request + ",\"targetHostname\":\"localhost\",\"targetPort\":" + shop.port() + ",\"usesHttps\":false}").contains("no such login"), "and not to another site");
            b.refused("create_repeater_tab", "{\"content\":" + request + ",\"targetHostname\":\"localhost\",\"targetPort\":" + shop.port() + ",\"usesHttps\":false}");
            int tab = b.ok("create_repeater_tab", "{\"content\":" + request + ",\"targetHostname\":\"127.0.0.1\",\"targetPort\":" + shop.port() + ",\"usesHttps\":false}").get("tabId").asInt();
            Expect.isTrue(!b.ok("repeater_get_tab", "{\"tabId\":" + tab + "}").raw().contains(BOB), "a tab is read without it");
            Expect.isTrue(b.refused("repeater_edit_tab", "{\"tabId\":" + tab + ",\"targetHostname\":\"localhost\"}").contains("carries the login"), "and is not pointed elsewhere with it");
            Expect.equal(shop.seen.size(), 1, "none of those was sent");
            Expect.isTrue(b.asked.size() <= asked + 2, "nor asked about");
        });

        test("a long login is out of a comparison too, whole or in part, and as a page writes it", (b, shop) -> {
            String jwt = "eyJhbGciOi." + "Ab1-_x.".repeat(120) + "end", cookie = "s%3Aabcdef%2Fghijkl%2Bmnop", plain = "s:abcdef/ghijkl+mnop";
            b.ctx.sessions().saveLogin(new AccountLogin("L", "127.0.0.1", shop.port(), false, Map.of("Authorization", "Bearer " + jwt, "Cookie", "sid=" + cookie), 0));
            int one = entry(b, shop.service(), "/a", "", json("{\"t\":\"" + jwt + "\",\"c\":\"" + plain + "\"}").replace("\r\n\r\n", "\r\nSet-Cookie: sid=" + cookie + "\r\nX-Token: " + jwt + "\r\n\r\n"));
            int two = entry(b, shop.service(), "/a", "", json("{\"t\":\"none\",\"c\":\"none\"}"));
            int line = entry(b, shop.service(), "/a", "", "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\nyou are " + jwt + " here");
            int other = entry(b, shop.service(), "/a", "", "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\nyou are nobody here");
            String r = b.ok("compare_responses", "{\"first\":" + one + ",\"second\":" + two + "}").raw() + b.ok("compare_responses", "{\"first\":" + line + ",\"second\":" + other + "}").raw();
            Expect.isTrue(!r.contains("eyJhbG") && !r.contains("Ab1") && !r.contains("abcdef"), "none of it: " + r);
            Expect.isTrue(r.contains("[login of L: Authorization]") && r.contains("[login of L: cookie sid, decoded]"), "said in words: " + r);
        });

        test("an account without a login there is not sent as, and a login that may be missing is told", (b, shop) -> {
            accounts(b, shop);
            int elsewhere = entry(b, new HttpService("other.test", 443, true), "/order/1", "", null);
            int asked = b.asked.size();
            Expect.isTrue(b.refused("send_as_accounts", "{\"accounts\":[\"A\"],\"historyId\":" + elsewhere + "}").contains("No login is saved for account A at https://other.test"), "another site");
            Expect.isTrue(b.refused("send_as_accounts", "{\"accounts\":[\"C\"],\"historyId\":1}").length() > 0, "no such account");
            Expect.isTrue(b.refused("save_account", "{\"name\":\"D\",\"historyId\":" + elsewhere + "}").contains("carries no login"), "nothing to save");
            Expect.equal(b.asked.size(), asked, "the person is not asked about any of it");
            Expect.isTrue(shop.seen.isEmpty(), "and nothing is sent");

            int odd = entry(b, shop.service(), "/order/1", "X-Company-Auth: abc\r\n", null);
            JsonValue r = b.ok("send_as_accounts", "{\"accounts\":[\"B\"],\"historyId\":" + odd + "}");
            Expect.isTrue(r.raw().contains("X-Company-Auth") && r.get("warning") != null, "it stayed in every send: " + r.raw());
            b.yes = false;
            shop.seen.clear();
            b.refused("send_as_accounts", "{\"accounts\":[\"A\"],\"historyId\":" + odd + "}");
            Expect.isTrue(shop.seen.isEmpty(), "a no sends nothing");
        });

        test("what is sent is what the person was shown, though a login changed meanwhile", (b, shop) -> {
            accounts(b, shop);
            int order = entry(b, shop.service(), "/order/1", "", null);
            b.meanwhile = () -> b.ctx.sessions().saveLogin(new AccountLogin("A", "127.0.0.1", shop.port(), false, Map.of("X-Other", "something-else-entirely"), 0));
            b.ok("send_as_accounts", "{\"accounts\":[\"A\"],\"loggedOut\":false,\"historyId\":" + order + "}");
            Expect.isTrue(shop.seen.size() == 1 && shop.seen.get(0).contains(ALICE), "as it was asked: " + shop.seen);
        });

        test("a login covers its own site, and is kept in the project", (b, shop) -> {
            AccountLogin wide = AccountLogin.at("A", "https://*.example.com", Map.of("Cookie", "sid=0123456789abcdef"));
            Expect.isTrue(wide.covers(new HttpService("api.example.com", 443, true)) && !wide.covers(new HttpService("example.com", 443, true))
                    && !wide.covers(new HttpService("notexample.com", 443, true)) && !wide.covers(new HttpService("api.example.com", 80, false)), "hosts below it, with its scheme");
            for (String bad : List.of("example.com", "https://*.com", "https://*.co.uk", "https://a.*.com", "https://a.com/path", "ftp://a.com", "https://*.0.0.1", "https://user@a.com")) {
                boolean refused = false;
                try { AccountLogin.at("A", bad, Map.of("Cookie", "a=b")); } catch (IllegalArgumentException e) { refused = true; }
                Expect.isTrue(refused, "not a site: " + bad);
            }
            boolean refused = false;
            try { AccountLogin.at("A", "https://a.com", Map.of("Cookie", "a=b\r\nHost: x")); } catch (IllegalArgumentException e) { refused = true; }
            Expect.isTrue(refused, "a header is one line");
            var sessions = b.ctx.sessions();
            sessions.saveLogin(wide);
            long before = b.ctx.changeStamp();
            sessions.saveLogin(AccountLogin.at("A", "https://api.example.com", Map.of("Authorization", "Bearer abcdefghijkl")));
            Expect.isTrue(b.ctx.changeStamp() > before, "the project is to be saved");
            Expect.isTrue(sessions.login("A", new HttpService("api.example.com", 443, true)).headers().containsKey("Authorization"), "the exact site is taken first");
            var out = new java.io.ByteArrayOutputStream();
            try (var o = new java.io.ObjectOutputStream(out)) { o.writeObject(sessions.snapshot()); }
            Object back;
            try (var in = opensuite.core.ProjectObjectFilter.forSnapshot(new java.io.ByteArrayInputStream(out.toByteArray()))) { back = in.readObject(); }
            var other = new opensuite.core.SuiteContext().sessions();
            other.restore((opensuite.session.SessionManager.State) back);
            Expect.equal(other.logins(), sessions.logins(), "read back from a project");
        });
    }
}
