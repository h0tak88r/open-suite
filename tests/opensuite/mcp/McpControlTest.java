package opensuite.mcp;

import opensuite.core.Json;
import opensuite.core.JsonValue;
import opensuite.core.SuiteContext;
import opensuite.repeater.RepeaterTool;
import opensuite.testkit.Expect;
import opensuite.testkit.FakeOrigin;
import opensuite.testkit.Harness;

import javax.swing.*;
import java.awt.*;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * An agent working Open Suite: full control, which is off until it is given and never asks; Repeater's tabs opened, sent, changed and
 * closed; and the window seen in pictures and worked by clicks, except where agents themselves are set up.
 */
public final class McpControlTest {

    /** A server with one agent, and what was asked about its calls. */
    private static final class Bench implements AutoCloseable {
        final SuiteContext ctx;
        final Agents agents;
        final Agents.Agent agent;
        final String token;
        final McpServer server;
        final HttpClient client = HttpClient.newHttpClient();
        final List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile boolean yes;

        Bench(boolean fullControl) throws Exception {
            McpAgentsTest.clearAgents();
            ctx = new SuiteContext();
            agents = new Agents(ctx.settings());
            token = agents.add("Worker");
            agent = agents.all().get(0);
            if (fullControl) agents.setFullControl(agent, true);
            server = new McpServer(ctx, 0, agents);
            server.setToolCallAuthorizer((who, tool, detail) -> { asked.add(tool + "|" + detail); return yes; });
        }

        void repeater() {
            edt(() -> { RepeaterTool tool = new RepeaterTool(); tool.init(ctx); tool.tabs(); });
        }

        JsonValue raw(String tool, String args) {
            try {
                HttpResponse<String> r = client.send(HttpRequest.newBuilder(URI.create(server.endpoint())).timeout(Duration.ofSeconds(30))
                        .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream").header("Authorization", "Bearer " + token)
                        .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                                + "\",\"arguments\":" + args + "}}")).build(), HttpResponse.BodyHandlers.ofString());
                Expect.equal(r.statusCode(), 200, "answered: " + r.body());
                return JsonValue.parse(r.body()).get("result");
            } catch (java.io.IOException | InterruptedException e) { throw new RuntimeException(e); }
        }

        JsonValue ok(String tool, String args) {
            JsonValue r = raw(tool, args);
            Expect.isTrue(r.get("isError") == null, tool + " works: " + r.raw());
            return r.get("structuredContent");
        }

        String refused(String tool, String args) {
            JsonValue r = raw(tool, args);
            Expect.isTrue(r.get("isError") != null, tool + " is refused: " + r.raw());
            return r.get("content").at(0).get("text").asString();
        }

        @Override public void close() {
            server.close();
            client.close();
            ctx.mcp().close();
            ctx.settings().setBool(opensuite.core.ProjectOptions.SCOPE_ADVANCED, false);   // the suites after this one share these settings
            McpAgentsTest.clearAgents();
        }
    }

    private interface Body { void run() throws Exception; }

    private static void test(String name, Body body) {
        Harness.test(name, () -> {
            try { body.run(); } catch (Exception e) { throw new RuntimeException(e); }
        });
    }

    private static void edt(Runnable r) {
        try { SwingUtilities.invokeAndWait(r); }
        catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof Error err) throw err;
            throw new RuntimeException(e.getCause());
        } catch (InterruptedException e) { throw new RuntimeException(e); }
    }

    private static String draft(int port, String path, String more) {
        return "{\"content\":" + Json.quote("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n") + ",\"targetHostname\":\"127.0.0.1\",\"targetPort\":" + port
                + ",\"usesHttps\":false" + more + "}";
    }

    /** The part of a snapshot whose text or tip is this. */
    private static int part(JsonValue snapshot, String kind, String text) {
        for (JsonValue p : snapshot.get("parts").asArray())
            if (kind.equals(p.get("kind").asString()) && (p.get("text") != null && text.equals(p.get("text").asString()))) return p.get("id").asInt();
        throw new AssertionError("no " + kind + " \"" + text + "\" in " + snapshot.raw());
    }

    public void run() {
        Harness.suite("mcp control");

        test("full control is off for a new agent, asks about nothing once given, covers every tool, and is kept", () -> {
            try (Bench b = new Bench(false)) {
                Expect.isFalse(b.agent.fullControl(), "a new agent does not have it");
                b.refused("set_project_options", "{\"advancedScopeEditor\":true}");
                Expect.equal(b.asked.size(), 1, "without it a change is asked about");
                b.agents.setTool(b.agent, "repeater_send", false);
                b.agents.setFullControl(b.agent, true);
                b.ok("set_project_options", "{\"advancedScopeEditor\":true}");
                Expect.equal(b.asked.size(), 1, "with it nothing is asked");
                Expect.isTrue(b.agent.mayUse("repeater_send"), "every tool may be used");
                Agents again = new Agents(b.ctx.settings());
                Expect.isTrue(again.all().get(0).fullControl(), "it is there after a restart");
                again.setFullControl(again.all().get(0), false);
                Expect.isFalse(again.all().get(0).mayUse("repeater_send"), "taken back, the agent has its own tools again");
                b.agents.setPaused(b.agent, true);
                Expect.isTrue(b.refused("set_project_options", "{\"advancedScopeEditor\":false}").contains("paused"), "a paused agent stays paused");
            }
        });

        test("a request is opened in Repeater, sent there and answered in one call", () -> {
            try (Bench b = new Bench(true); FakeOrigin origin = new FakeOrigin()) {
                b.repeater();
                JsonValue r = b.ok("create_repeater_tab", draft(origin.port(), "/echo/one", ",\"tabName\":\"One\",\"send\":true"));
                Expect.equal(r.get("status").asInt(), 200, "the response's status");
                Expect.isTrue(r.get("response").get("body").get("text").asString().contains("GET /echo/one"), "and its body");
                Expect.equal(origin.seen.toString(), "[GET /echo/one]", "sent once");
                Expect.equal(b.asked.size(), 0, "and nobody was asked");
                int id = r.get("tabId").asInt();
                JsonValue tab = b.ok("repeater_list_tabs", "{}").get("tabs").at(0);
                Expect.isTrue(tab.get("tabId").asInt() == id && "One".equals(tab.get("title").asString()) && tab.get("sends").asInt() == 1, tab.raw());
                Expect.equal(b.ctx.store().all().get(0).number(), r.get("historyId").asInt(), "it is in the history, as Repeater's own");

                r = b.ok("repeater_send", "{\"tabId\":" + id + ",\"content\":" + Json.quote("GET /echo/two HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n") + "}");
                Expect.isTrue(r.get("response").get("body").get("text").asString().contains("GET /echo/two"), "the same tab, with a new request");
                Expect.isTrue(b.ok("repeater_get_tab", "{\"tabId\":" + id + "}").get("request").get("headers").asString().startsWith("GET /echo/two"), "which the tab now shows");
                b.ok("create_repeater", "{\"id\":" + r.get("historyId").asInt() + ",\"send\":true}");
                Expect.equal(origin.seen.toString(), "[GET /echo/one, GET /echo/two, GET /echo/two]", "a history entry is sent again");
            }
        });

        test("without full control a tab opened to be sent shows its request in the question, and a no sends nothing", () -> {
            try (Bench b = new Bench(false); FakeOrigin origin = new FakeOrigin()) {
                b.repeater();
                b.refused("create_repeater_tab", draft(origin.port(), "/echo/secret", ",\"send\":true"));
                Expect.isTrue(b.asked.get(0).contains("GET /echo/secret") && b.asked.get(0).contains(":" + origin.port()), "the question: " + b.asked);
                b.yes = true;
                int id = b.ok("create_repeater_tab", draft(origin.port(), "/echo/open", "")).get("tabId").asInt();
                Expect.isTrue(b.asked.get(1).endsWith("|"), "opening without sending shows no request to send");
                b.yes = false;
                b.refused("repeater_send", "{\"tabId\":" + id + "}");
                Expect.isTrue(b.asked.get(2).contains("GET /echo/open"), "sending a tab shows what the tab holds");
                Expect.equal(origin.seen.size(), 0, "nothing was sent");
            }
        });

        test("a tab is changed, a failed send says why and can be repeated, a slow one is left waiting and cancelled, and a tab is closed", () -> {
            try (Bench b = new Bench(true); FakeOrigin origin = new FakeOrigin()) {
                b.repeater();
                int free;
                try (var s = new java.net.ServerSocket(0)) { free = s.getLocalPort(); }
                int id = b.ok("create_repeater_tab", draft(free, "/echo/x", "")).get("tabId").asInt();
                Expect.isTrue(b.refused("repeater_send", "{\"tabId\":" + id + "}").contains("no response"), "nothing listens there");
                JsonValue row = b.ok("repeater_edit_tab", "{\"tabId\":" + id + ",\"targetPort\":" + origin.port() + ",\"tabName\":\"Say \\\"hi\\\"\"}");
                Expect.isTrue(row.get("target").asString().endsWith(":" + origin.port()) && "Say \"hi\"".equals(row.get("title").asString()), row.raw());
                Expect.equal(b.ok("repeater_send", "{\"tabId\":" + id + "}").get("status").asInt(), 200, "now it is answered");
                origin.delayMs = 4000;
                Expect.equal(b.ok("repeater_send", "{\"tabId\":" + id + ",\"timeoutSeconds\":1}").get("status").asString(), "sending", "not answered in time");
                Expect.isTrue(b.refused("repeater_send", "{\"tabId\":" + id + "}").contains("still sending"), "one send at a time");
                b.ok("repeater_cancel", "{\"tabId\":" + id + "}");
                Expect.isTrue(b.refused("repeater_cancel", "{\"tabId\":" + id + "}").contains("Nothing"), "nothing left to cancel");
                Expect.isTrue(b.refused("repeater_close_tab", "{\"tabId\":" + id + "}").contains("last tab"), "the last tab stays");
                int second = b.ok("create_repeater_tab", draft(origin.port(), "/echo/y", "")).get("tabId").asInt();
                b.ok("repeater_close_tab", "{\"tabId\":" + id + "}");
                JsonValue left = b.ok("repeater_list_tabs", "{}").get("tabs");
                Expect.isTrue(left.asArray().size() == 1 && left.at(0).get("tabId").asInt() == second, "the other keeps its number: " + left.raw());
                Expect.isTrue(b.refused("repeater_get_tab", "{\"tabId\":" + id + "}").contains("No Repeater tab"), "the closed one is gone");
            }
        });

        test("the window is listed, clicked, filled in and pictured, and a picture never replaces a file", () -> {
            if (GraphicsEnvironment.isHeadless()) return;
            JFrame[] frame = new JFrame[1];
            List<String> done = new ArrayList<>();
            JTextField[] field = new JTextField[1];
            Path folder = Files.createTempDirectory("shots");
            try (Bench b = new Bench(true)) {
                edt(() -> {
                    JButton go = new JButton("Go");
                    go.addActionListener(e -> done.add("go"));
                    JButton off = new JButton("Off");
                    off.setEnabled(false);
                    JButton ask = new JButton("Ask");
                    ask.addActionListener(e -> done.add("answer " + JOptionPane.showConfirmDialog(frame[0], "Sure?", "Question", JOptionPane.YES_NO_OPTION)));
                    JCheckBox box = new JCheckBox("Box");
                    field[0] = new JTextField(12);
                    JTable table = new JTable(new Object[][] {{ "a", "1" }, { "b", "2" }}, new Object[] { "Name", "Value" });
                    JMenuBar bar = new JMenuBar();
                    JMenu menu = new JMenu("File");
                    JMenuItem item = new JMenuItem("Save...");
                    item.addActionListener(e -> done.add("save"));
                    menu.add(item);
                    bar.add(menu);
                    frame[0] = new JFrame("Bench");
                    frame[0].setJMenuBar(bar);
                    frame[0].setLayout(new FlowLayout());
                    for (Component c : new Component[] { go, off, ask, box, field[0], new JScrollPane(table) }) frame[0].add(c);
                    frame[0].setSize(640, 480);
                    frame[0].setVisible(true);
                    b.ctx.setFrame(frame[0]);
                });
                JsonValue seen = b.ok("ui_snapshot", "{}");
                b.ok("ui_click", "{\"id\":" + part(seen, "button", "Go") + "}");
                JsonValue at = null;
                for (JsonValue p : seen.get("parts").asArray()) if (p.get("text") != null && "Go".equals(p.get("text").asString())) at = p;
                b.ok("ui_click", "{\"x\":" + (at.get("x").asInt() + 8) + ",\"y\":" + (at.get("y").asInt() + 8) + "}");
                Expect.equal(done.toString(), "[go, go]", "by its number and by its place");
                Expect.isTrue(b.refused("ui_click", "{\"id\":" + part(seen, "button", "Off") + "}").contains("switched off"), "a button that is off");
                b.ok("ui_set", "{\"id\":" + part(seen, "checkbox", "Box") + ",\"selected\":true}");
                int text = -1, table = -1;
                for (JsonValue p : seen.get("parts").asArray()) {
                    if ("text".equals(p.get("kind").asString())) text = p.get("id").asInt();
                    if ("table".equals(p.get("kind").asString())) { table = p.get("id").asInt(); Expect.isTrue(p.raw().contains("\"cells\":[\"b\",\"2\"]"), p.raw()); }
                }
                b.ok("ui_set", "{\"id\":" + text + ",\"text\":\"one\"}");
                b.ok("ui_type", "{\"id\":" + text + ",\"text\":\" two\"}");
                b.ok("ui_key", "{\"id\":" + text + ",\"key\":\"BACK_SPACE\"}");
                edt(() -> done.add(field[0].getText()));
                Expect.equal(done.get(2), "one tw", "set, typed and one letter taken back");
                b.ok("ui_set", "{\"id\":" + table + ",\"index\":1}");
                b.ok("ui_menu", "{\"path\":[\"file\",\"Save\"]}");
                Expect.equal(done.get(3), "save", "from the menu bar");
                Expect.isTrue(b.refused("ui_menu", "{\"path\":[\"File\",\"Open\"]}").contains("Save..."), "a wrong name lists the right ones");
                JsonValue after = b.ok("ui_snapshot", "{}");
                Expect.isTrue(after.raw().contains("\"selectedRow\":1") && after.raw().contains("\"text\":\"Box\",\"selected\":true"), after.raw());

                b.ok("ui_click", "{\"id\":" + part(seen, "button", "Ask") + "}");
                JsonValue dialog = b.ok("ui_snapshot", "{}");
                Expect.isTrue(dialog.get("windows").raw().contains("\"Question\""), "the window it opened is listed: " + dialog.raw());
                Expect.isTrue(b.refused("ui_click", "{\"id\":" + part(seen, "button", "Go") + "}").contains("Question"), "what is behind it waits");
                b.ok("ui_click", "{\"id\":" + part(dialog, "button", "Yes") + "}");
                Expect.equal(done.get(4), "answer 0", "and it is answered");

                Path shot = folder.resolve("new/window.png");
                JsonValue picture = b.raw("take_screenshot", "{\"scale\":2,\"saveTo\":" + Json.quote(shot.toString()) + "}");
                Expect.equal(picture.get("content").at(0).get("type").asString(), "image", "a picture: " + picture.get("content").at(1).raw());
                var image = javax.imageio.ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(picture.get("content").at(0).get("data").asString())));
                Expect.equal(image.getWidth(), 2 * frame[0].getRootPane().getWidth(), "at twice the size");
                Expect.equal(javax.imageio.ImageIO.read(shot.toFile()).getWidth(), image.getWidth(), "and in the file");
                Expect.isTrue(b.refused("take_screenshot", "{\"saveTo\":" + Json.quote(shot.toString()) + "}").contains("already a file"), "never over another");
                Expect.isTrue(b.refused("take_screenshot", "{\"saveTo\":\"shot.png\"}").contains("absolute"), "nor to a place not named in full");
            } finally {
                edt(() -> { if (frame[0] != null) frame[0].dispose(); });
                try (var files = Files.walk(folder)) { files.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete()); }
            }
        });

        test("an open menu with a window of its own is in the picture and is worked as part of the window it was opened from", () -> {
            if (GraphicsEnvironment.isHeadless()) return;
            JFrame[] frame = new JFrame[1];
            JWindow[] search = new JWindow[1];
            List<String> done = new ArrayList<>();
            try (Bench b = new Bench(true)) {
                JTextField typed = new JTextField(12);
                edt(() -> {
                    frame[0] = new JFrame("Bench");
                    JPanel area = new JPanel();
                    JPopupMenu menu = new JPopupMenu();
                    menu.setLightWeightPopupEnabled(false);
                    JMenuItem copy = new JMenuItem("Copy");
                    copy.setOpaque(true);
                    copy.setBackground(Color.RED);
                    copy.setPreferredSize(new Dimension(120, 40));
                    copy.addActionListener(e -> done.add("copy"));
                    menu.add(copy);
                    menu.add("Other");
                    area.setComponentPopupMenu(menu);
                    area.addMouseListener(new java.awt.event.MouseAdapter() { });
                    frame[0].add(area);
                    frame[0].setSize(400, 300);
                    frame[0].setVisible(true);
                    b.ctx.setFrame(frame[0]);
                });
                b.ok("ui_click", "{\"x\":100,\"y\":100,\"button\":\"right\"}");
                JsonValue seen = b.ok("ui_snapshot", "{}");
                Expect.equal(seen.get("windows").asArray().size(), 1, "the menu is not a window to look for: " + seen.get("windows").raw());
                JsonValue copy = null;
                for (JsonValue p : seen.get("parts").asArray()) if (p.get("text") != null && "Copy".equals(p.get("text").asString())) copy = p;
                Expect.isTrue(copy != null, "the menu is listed: " + seen.raw());
                int x = copy.get("x").asInt() + copy.get("width").asInt() - 6, y = copy.get("y").asInt() + 6;
                Expect.isTrue(copy.get("x").asInt() >= 95 && copy.get("y").asInt() >= 95, "at its place in the window: " + copy.raw());
                JsonValue picture = b.raw("take_screenshot", "{}");
                var image = javax.imageio.ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(picture.get("content").at(0).get("data").asString())));
                Expect.equal(image.getRGB(x, y) & 0xFFFFFF, 0xFF0000, "and painted there");
                b.ok("ui_click", "{\"x\":" + x + ",\"y\":" + y + "}");
                Expect.equal(done.toString(), "[copy]", "a click at that place is a click on it");

                b.ok("ui_click", "{\"x\":100,\"y\":100,\"button\":\"right\"}");
                b.ok("ui_key", "{\"key\":\"ESCAPE\"}");
                Expect.isFalse(b.ok("ui_snapshot", "{}").raw().contains("\"Copy\""), "Escape closes it");

                edt(() -> {
                    search[0] = new JWindow(frame[0]);
                    search[0].add(typed);
                    search[0].pack();
                    search[0].setLocationRelativeTo(frame[0]);
                    search[0].setVisible(true);
                });
                b.ok("ui_type", "{\"text\":\"scope\"}");
                edt(() -> done.add(typed.getText()));
                Expect.equal(done.get(1), "scope", "a floating search takes what is typed");
            } finally {
                edt(() -> { if (search[0] != null) search[0].dispose(); if (frame[0] != null) frame[0].dispose(); });
            }
        });

        test("full control sends as test accounts unasked, and the window shows no login", () -> {
            if (GraphicsEnvironment.isHeadless()) return;
            JFrame[] frame = new JFrame[1];
            try (Bench b = new Bench(true); FakeOrigin origin = new FakeOrigin()) {
                String secret = "0123456789".repeat(30);
                b.ctx.sessions().saveLogin(opensuite.session.AccountLogin.at("A", "http://127.0.0.1:" + origin.port(), java.util.Map.of("Cookie", "sid=" + secret)));
                JsonValue r = b.ok("send_as_accounts", "{\"accounts\":[\"A\"]," + draft(origin.port(), "/echo/a", "").substring(1));
                Expect.isTrue(r.get("results").asArray().size() == 2 && r.get("results").at(0).get("status").asInt() == 200, r.raw());
                Expect.isTrue(origin.seen.size() == 2 && b.asked.isEmpty(), "sent twice and nobody asked");
                edt(() -> {
                    frame[0] = new JFrame("Bench");
                    frame[0].setLayout(new FlowLayout());
                    frame[0].add(new JLabel("sid=" + secret));
                    frame[0].add(new JTextArea("sid=" + secret, 3, 20));
                    frame[0].add(new JScrollPane(new JTable(new Object[][] {{ "sid", secret }}, new Object[] { "Name", "Value" })));
                    frame[0].setSize(640, 480);
                    frame[0].setVisible(true);
                    b.ctx.setFrame(frame[0]);
                });
                String seen = b.ok("ui_snapshot", "{\"labels\":true}").raw();
                Expect.isTrue(!seen.contains("0123456789") && seen.contains("[login of A: cookie sid]"), "no part of it, however short it is cut: " + seen);
                SwingUtilities.invokeLater(() -> opensuite.session.AccountDialog.save(frame[0], b.ctx.sessions(), new opensuite.core.HttpService("a.test", 443, true),
                        new opensuite.core.HttpMessage("GET / HTTP/1.1\r\nHost: a.test\r\nCookie: sid=not-saved-yet-0123\r\n\r\n".getBytes())));
                String hidden = "";
                for (int i = 0; i < 50 && hidden.isEmpty(); i++) {
                    Thread.sleep(100);
                    JsonValue x = b.raw("ui_snapshot", "{}");
                    Expect.isFalse(x.raw().contains("not-saved-yet"), "the account window is not read");
                    if (x.get("isError") != null) hidden = x.raw();
                }
                Expect.isTrue(hidden.contains("login"), "and says why: " + hidden);
                b.refused("take_screenshot", "{}");
                edt(() -> { for (Window w : Window.getWindows()) if (w instanceof JDialog d && "Test account".equals(d.getTitle())) d.dispose(); });
            } finally {
                edt(() -> { if (frame[0] != null) frame[0].dispose(); });
            }
        });

        test("no agent can work the Agents tab or answer the question about an agent, full control or not", () -> {
            if (GraphicsEnvironment.isHeadless()) return;
            JFrame[] frame = new JFrame[1];
            try (Bench b = new Bench(true)) {
                edt(() -> {
                    frame[0] = new JFrame("Bench");
                    frame[0].add(new AgentsTool.AgentsPanel(b.ctx.mcp()));
                    frame[0].setSize(900, 600);
                    b.ctx.mcp().agents().add("Shown");
                    frame[0].setVisible(true);
                    b.ctx.setFrame(frame[0]);
                });
                JsonValue seen = b.ok("ui_snapshot", "{}");
                Expect.isTrue(b.refused("ui_click", "{\"id\":" + part(seen, "button", AgentsTool.AgentsPanel.CONNECT) + "}").contains("Agents tab"), "a button there");

                boolean[] answer = { true };
                Thread asking = new Thread(() -> answer[0] = McpService.askFirst("Other", "send_http1_request", "GET / HTTP/1.1"));
                asking.start();
                JsonValue question = null;
                for (int i = 0; i < 50 && (question == null || !question.raw().contains("Agent request")); i++) { Thread.sleep(100); question = b.ok("ui_snapshot", "{}"); }
                int allow = part(question, "button", "Allow");
                Expect.isTrue(b.refused("ui_click", "{\"id\":" + allow + "}").contains("person's own"), "Allow");
                Expect.isTrue(b.refused("ui_key", "{\"key\":\"ENTER\"}").contains("person's own"), "a key in it");
                Expect.isTrue(asking.isAlive(), "the question is still there");
                edt(() -> { for (Window w : Window.getWindows()) if (w instanceof JDialog d && "Agent request".equals(d.getTitle())) d.dispose(); });
                asking.join(5000);
                Expect.isFalse(answer[0], "closed, it is a no");

                AgentsTool.AgentsPanel panel = (AgentsTool.AgentsPanel) frame[0].getContentPane().getComponent(0);
                SwingUtilities.invokeLater(() -> panel.showConnection("Other", "a-token-of-another"));
                String hidden = "";
                for (int i = 0; i < 50 && hidden.isEmpty(); i++) {
                    Thread.sleep(100);
                    JsonValue r = b.raw("ui_snapshot", "{}");
                    Expect.isFalse(r.raw().contains("a-token-of-another"), "another agent's token is not read");
                    if (r.get("isError") != null) hidden = r.raw();
                }
                Expect.isTrue(hidden.contains("token"), "the window with a token is not read: " + hidden);
                Expect.isTrue(b.refused("take_screenshot", "{}").contains("token"), "nor pictured");
                Expect.isTrue(b.refused("ui_key", "{\"key\":\"ENTER\"}").contains("person's own"), "nor worked");
                edt(() -> { for (Window w : Window.getWindows()) if (w instanceof JDialog d && "Connect Other".equals(d.getTitle())) d.dispose(); });
            } finally {
                edt(() -> { if (frame[0] != null) frame[0].dispose(); });
            }
        });
    }
}
