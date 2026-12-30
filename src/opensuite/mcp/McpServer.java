package opensuite.mcp;

import opensuite.core.Json;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import opensuite.core.SuiteContext;
import opensuite.core.JsonValue;
import opensuite.session.AccountLogin;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Set;

/**
 * Local, stateless MCP Streamable HTTP transport for the current project. A client is known by its agent's token: an agent that is
 * paused is refused, sees only the tools it may use, and each call it makes is put on its record. Calls that change something in
 * Open Suite are asked about first.
 */
public final class McpServer implements AutoCloseable {
    private static final String VERSION = "2025-11-25";
    private static final Set<String> VERSIONS = Set.of(VERSION, "2025-06-18", "2025-03-26");
    private static final String MODERN_VERSION = "2026-07-28";
    private static final String SUPPORTED_VERSIONS = "[\"2026-07-28\",\"2025-11-25\",\"2025-06-18\",\"2025-03-26\"]";
    private static final String SERVER_INFO = "{\"name\":\"open-suite\",\"version\":\"1.0.0\"}";
    private static final String CACHE_HINTS = "\"ttlMs\":0,\"cacheScope\":\"private\"";
    /** Room for a request with a large body or long cookies, which an agent sends whole. */
    private static final int REQUEST_LIMIT = 4 * 1024 * 1024;
    private static final String EMPTY_SCHEMA = """
            {"type":"object","properties":{},"additionalProperties":false}
            """;
    private static final String PROJECT_OPTIONS_SCHEMA = """
            {"type":"object","properties":{
              "advancedScopeEditor":{"type":"boolean"},"keepAuditBodies":{"type":"boolean"},
              "bodyCapBytes":{"type":"integer","minimum":0,"maximum":1073741824,"multipleOf":1024},
              "auditMemoryBytes":{"type":"integer","minimum":1048576,"maximum":1073741824,"multipleOf":1048576},
              "webSocketMemoryBytes":{"type":"integer","minimum":1048576,"maximum":1073741824,"multipleOf":1048576},
              "logOutOfScope":{"type":"boolean"}},"minProperties":1,"additionalProperties":false}
            """;
    private static final String USER_OPTIONS_SCHEMA = """
            {"type":"object","properties":{
              "editorFontFamily":{"type":"string","minLength":1},
              "editorFontSize":{"type":"integer","minimum":6,"maximum":40},
              "releaseChannel":{"type":"string","enum":["Stable","Early Adopter"]}},
             "anyOf":[{"required":["editorFontFamily","editorFontSize"]},{"required":["releaseChannel"]}],
             "dependentRequired":{"editorFontFamily":["editorFontSize"],"editorFontSize":["editorFontFamily"]},
             "additionalProperties":false}
            """;
    private static final String PAGE_SCHEMA = """
            {"type":"object","properties":{
              "offset":{"type":"integer","minimum":0,"default":0},
              "limit":{"type":"integer","minimum":1,"maximum":200,"default":50},
              "count":{"type":"integer","minimum":1,"maximum":200,"description":"Alternative to limit."},
              "search":{"type":"string","description":"Case-insensitive search in the listed metadata."},
              "regex":{"type":"boolean","default":false,"description":"Interpret search as a regular expression."},
              "searchContent":{"type":"boolean","default":false,"description":"Also search recorded text when available."}},
             "additionalProperties":false}
            """;
    private static final String COMPAT_PAGE_SCHEMA = """
            {"type":"object","properties":{"count":{"type":"integer","minimum":1,"maximum":200},
              "offset":{"type":"integer","minimum":0}},"required":["count","offset"],"additionalProperties":false}
            """;
    private static final String COMPAT_REGEX_SCHEMA = """
            {"type":"object","properties":{"count":{"type":"integer","minimum":1,"maximum":200},
              "offset":{"type":"integer","minimum":0},"regex":{"type":"string"}},
              "required":["count","offset","regex"],"additionalProperties":false}
            """;
    private static final String ID_SCHEMA = """
            {"type":"object","properties":{"id":{"type":"integer","minimum":1}},
             "required":["id"],"additionalProperties":false}
            """;
    private static final String FRAME_SCHEMA = """
            {"type":"object","properties":{"index":{"type":"integer","minimum":0}},
             "required":["index"],"additionalProperties":false}
            """;
    private static final String REPEATER_TAB_SCHEMA = """
            {"type":"object","properties":{
              "content":{"type":"string"},"targetHostname":{"type":"string","minLength":1},
              "targetPort":{"type":"integer","minimum":1,"maximum":65535},"usesHttps":{"type":"boolean"},
              "tabName":{"type":"string"}},
             "required":["content","targetHostname","targetPort","usesHttps"],"additionalProperties":false}
            """;
    /** The two choices every tool that opens a Repeater tab has besides its own. */
    private static final String SEND_FIELDS = """
            "send":{"type":"boolean","default":false,"description":"Press Send in the new tab and return the response."},
              "timeoutSeconds":{"type":"integer","minimum":1,"maximum":600,"default":60}""";
    private static final String HISTORY_REPEATER_SCHEMA = """
            {"type":"object","properties":{"id":{"type":"integer","minimum":1},
              %s},"required":["id"],"additionalProperties":false}
            """.formatted(SEND_FIELDS);
    private static final String REPEATER_OPEN_SCHEMA = REPEATER_TAB_SCHEMA.replace("\"tabName\":{\"type\":\"string\"}},",
            "\"tabName\":{\"type\":\"string\"}," + SEND_FIELDS + "},");
    private static final String TAB_ID_SCHEMA = """
            {"type":"object","properties":{"tabId":{"type":"integer","minimum":1}},
             "required":["tabId"],"additionalProperties":false}
            """;
    private static final String REPEATER_EDIT_SCHEMA = """
            {"type":"object","properties":{"tabId":{"type":"integer","minimum":1},
              "content":{"type":"string","description":"The whole new request."},
              "targetHostname":{"type":"string","minLength":1},"targetPort":{"type":"integer","minimum":1,"maximum":65535},
              "usesHttps":{"type":"boolean"},"mode":{"type":"string","enum":["HTTP_1","HTTP_2","HTTP_2_IGNORE_ALPN","AUTO"]},
              "tabName":{"type":"string","minLength":1}},"required":["tabId"],"minProperties":2,"additionalProperties":false}
            """;
    private static final String REPEATER_SEND_SCHEMA = """
            {"type":"object","properties":{"tabId":{"type":"integer","minimum":1},
              "content":{"type":"string","description":"Put this whole request in the tab first."},
              "timeoutSeconds":{"type":"integer","minimum":1,"maximum":600,"default":60}},
             "required":["tabId"],"additionalProperties":false}
            """;
    private static final String COMPARE_SCHEMA = """
            {"type":"object","properties":{"first":{"type":"integer","minimum":1,"description":"History ID."},
              "second":{"type":"integer","minimum":1,"description":"History ID."},
              "maxChanges":{"type":"integer","minimum":1,"maximum":200,"default":30}},
             "required":["first","second"],"additionalProperties":false}
            """;
    private static final String MARK_SCHEMA = """
            {"type":"object","properties":{"id":{"type":"integer","minimum":1,"description":"History ID."},
              "notes":{"type":"string","minLength":1,"maxLength":4000,"description":"Added under the notes already there."},
              "highlight":{"type":"string","enum":[%s]},
              "organizer":{"type":"boolean","description":"Save the request and response to Organizer, with the notes."}},
             "required":["id"],"minProperties":2,"additionalProperties":false}
            """.formatted(String.join(",", java.util.Arrays.stream(opensuite.ui.Theme.HIGHLIGHTS).map(c -> Json.quote(c[1])).toList()));
    private static final String SAVE_ACCOUNT_SCHEMA = """
            {"type":"object","properties":{"name":{"type":"string","minLength":1,"maxLength":40},
              "historyId":{"type":"integer","minimum":1,"description":"A request that was sent while logged in as this account."},
              "headers":{"type":"array","items":{"type":"string"},"minItems":1,"maxItems":20,
               "description":"The names of the headers that make the login, when they are not the usual Cookie, Authorization and X-...-Token."}},
             "required":["name","historyId"],"additionalProperties":false}
            """;
    private static final String SEND_AS_SCHEMA = """
            {"type":"object","properties":{
              "accounts":{"type":"array","items":{"type":"string"},"minItems":1,"maxItems":10,"description":"Names from list_accounts. The others are compared with the first."},
              "loggedOut":{"type":"boolean","default":true,"description":"Also send it with no login."},
              "historyId":{"type":"integer","minimum":1},"tabId":{"type":"integer","minimum":1},
              "content":{"type":"string"},"targetHostname":{"type":"string","minLength":1},
              "targetPort":{"type":"integer","minimum":1,"maximum":65535},"usesHttps":{"type":"boolean"},
              "maxChanges":{"type":"integer","minimum":1,"maximum":200,"default":10}},
             "required":["accounts"],"additionalProperties":false}
            """;
    private static final String SCREENSHOT_SCHEMA = """
            {"type":"object","properties":{
              "tool":{"type":"string","description":"Open this tool first, such as repeater or proxy."},
              "repeaterTabId":{"type":"integer","minimum":1,"description":"Open Repeater on this tab first."},
              "window":{"type":"integer","description":"A window's id from ui_snapshot; by default the one in use."},
              "id":{"type":"integer","description":"Only this part, by its id from ui_snapshot."},
              "scale":{"type":"number","minimum":0.25,"maximum":3,"default":1,"description":"2 gives sharper text; ui_click places are pixels at scale 1."},
              "saveTo":{"type":"string","description":"Also write the PNG to this absolute path. An existing file is never replaced."},
              "includeImage":{"type":"boolean","default":true}},"additionalProperties":false}
            """;
    private static final String UI_SNAPSHOT_SCHEMA = """
            {"type":"object","properties":{"window":{"type":"integer"},
              "labels":{"type":"boolean","default":false,"description":"List plain labels too."}},"additionalProperties":false}
            """;
    private static final String UI_CLICK_SCHEMA = """
            {"type":"object","properties":{"id":{"type":"integer"},"window":{"type":"integer"},
              "x":{"type":"integer"},"y":{"type":"integer"},"button":{"type":"string","enum":["left","right","middle"],"default":"left"},
              "clicks":{"type":"integer","minimum":1,"maximum":3,"default":1},
              "modifiers":{"type":"array","items":{"type":"string","enum":["shift","ctrl","alt","meta"]}}},"additionalProperties":false}
            """;
    private static final String UI_SET_SCHEMA = """
            {"type":"object","properties":{"id":{"type":"integer"},"text":{"type":"string"},"selected":{"type":"boolean"},
              "index":{"type":"integer","minimum":0}},"required":["id"],"minProperties":2,"maxProperties":2,"additionalProperties":false}
            """;
    private static final String UI_TYPE_SCHEMA = """
            {"type":"object","properties":{"id":{"type":"integer"},"text":{"type":"string"}},"required":["text"],"additionalProperties":false}
            """;
    private static final String UI_KEY_SCHEMA = """
            {"type":"object","properties":{"id":{"type":"integer"},"key":{"type":"string","minLength":1,"maxLength":60}},
             "required":["key"],"additionalProperties":false}
            """;
    private static final String UI_SCROLL_SCHEMA = """
            {"type":"object","properties":{"id":{"type":"integer"},"window":{"type":"integer"},"x":{"type":"integer"},"y":{"type":"integer"},
              "notches":{"type":"integer","minimum":-100,"maximum":100}},"required":["notches"],"additionalProperties":false}
            """;
    private static final String UI_MENU_SCHEMA = """
            {"type":"object","properties":{"path":{"type":"array","items":{"type":"string"},"minItems":1,"maxItems":6}},
             "required":["path"],"additionalProperties":false}
            """;
    private static final String TOOL_NAME_SCHEMA = """
            {"type":"object","properties":{"name":{"type":"string","minLength":1}},"required":["name"],"additionalProperties":false}
            """;
    private static final String EDITOR_CONTENT_SCHEMA = """
            {"type":"object","properties":{"text":{"type":"string"}},
             "required":["text"],"additionalProperties":false}
            """;
    private static final String REPEATER_HTTP2_SCHEMA = """
            {"type":"object","properties":{
              "pseudoHeaders":{"type":"object","additionalProperties":{"type":"string"}},
              "headers":{"type":"object","additionalProperties":{"type":"string"}},
              "requestBody":{"type":"string"},"targetHostname":{"type":"string","minLength":1},
              "targetPort":{"type":"integer","minimum":1,"maximum":65535},"usesHttps":{"type":"boolean"},
              "tabName":{"type":"string"}},
             "required":["pseudoHeaders","headers","requestBody","targetHostname","targetPort","usesHttps"],
             "additionalProperties":false}
            """;
    private static final String REPEATER_HTTP2_OPEN_SCHEMA = REPEATER_HTTP2_SCHEMA.replace("\"tabName\":{\"type\":\"string\"}},",
            "\"tabName\":{\"type\":\"string\"}," + SEND_FIELDS + "},");
    private static final String COLLABORATOR_PAYLOAD_SCHEMA = """
            {"type":"object","properties":{"customData":{"type":"string","maxLength":29,
             "pattern":"^[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?$"}},"additionalProperties":false}
            """;
    private static final String COLLABORATOR_INTERACTIONS_SCHEMA = """
            {"type":"object","properties":{"payloadId":{"type":"string","minLength":1},
              "offset":{"type":"integer","minimum":0,"default":0},
              "limit":{"type":"integer","minimum":1,"maximum":200,"default":50},
              "count":{"type":"integer","minimum":1,"maximum":200}},"additionalProperties":false}
            """;
    private static final String TASK_STATE_SCHEMA = """
            {"type":"object","properties":{"running":{"type":"boolean"}},
             "required":["running"],"additionalProperties":false}
            """;
    private static final String INTERCEPT_SCHEMA = """
            {"type":"object","properties":{"intercepting":{"type":"boolean"}},
             "required":["intercepting"],"additionalProperties":false}
            """;
    private static final String TEXT_SCHEMA = """
            {"type":"object","properties":{"text":{"type":"string"},"content":{"type":"string"}},
             "oneOf":[{"required":["text"]},{"required":["content"]}],
             "additionalProperties":false}
            """;
    private static final String RANDOM_SCHEMA = """
            {"type":"object","properties":{"length":{"type":"integer","minimum":1},
             "characters":{"type":"string","minLength":1},"characterSet":{"type":"string","minLength":1}},
             "required":["length"],"oneOf":[{"required":["characters"]},{"required":["characterSet"]}],
             "additionalProperties":false}
            """;

    private record Tool(String name, String description, String schema, boolean readOnly) {
        String definition() {
            return """
                    {"name":"%s","description":"%s","inputSchema":%s,
                     "annotations":{"readOnlyHint":%s,"destructiveHint":false,"openWorldHint":%s}}
                    """.formatted(name, description, schema, readOnly, sends(name));
        }
    }

    private static final List<Tool> TOOLS = List.of(
            new Tool("get_http_traffics", "List HTTP history metadata. Use nextOffset to continue.", PAGE_SCHEMA, true),
            new Tool("get_websocket_traffics", "List captured WebSocket frame metadata. Use nextOffset to continue.", PAGE_SCHEMA, true),
            new Tool("get_http_traffic", "Read one captured HTTP exchange by history ID.", ID_SCHEMA, true),
            new Tool("get_websocket_traffic", "Read one captured WebSocket frame by its current history index.", FRAME_SCHEMA, true),
            new Tool("get_organizer_items", "List saved Organizer items. Use nextOffset to continue.", PAGE_SCHEMA, true),
            new Tool("get_organizer_item", "Read a saved Organizer item by its current list index.", FRAME_SCHEMA, true),
            new Tool("get_proxy_http_history", "Read captured HTTP history with messages.", COMPAT_PAGE_SCHEMA, true),
            new Tool("get_proxy_http_history_regex", "Search HTTP history and include matching messages.", COMPAT_REGEX_SCHEMA, true),
            new Tool("get_proxy_websocket_history", "Read WebSocket history with frame payloads.", COMPAT_PAGE_SCHEMA, true),
            new Tool("get_proxy_websocket_history_regex", "Search WebSocket history and include matching payloads.", COMPAT_REGEX_SCHEMA, true),
            new Tool("get_organizer_items_regex", "Search Organizer items and include matching messages.", COMPAT_REGEX_SCHEMA, true),
            new Tool("get_scanner_issues", "List recorded scanner findings. Use nextOffset to continue.", PAGE_SCHEMA, true),
            new Tool("get_scanner_issue", "Read the description and remediation of a recorded finding by list index.", FRAME_SCHEMA, true),
            new Tool("generate_collaborator_payload", "Generate a Collaborator payload host and ID from the running session.", COLLABORATOR_PAYLOAD_SCHEMA, true),
            new Tool("get_collaborator_interactions", "Read recorded Collaborator callbacks, optionally filtered by payloadId.", COLLABORATOR_INTERACTIONS_SCHEMA, true),
            new Tool("output_project_options", "Read project storage and scope options.", EMPTY_SCHEMA, true),
            new Tool("output_user_options", "Read editor font and release channel preferences.", EMPTY_SCHEMA, true),
            new Tool("set_project_options", "Save allowlisted project storage, logging, and scope-editor options.", PROJECT_OPTIONS_SCHEMA, false),
            new Tool("set_user_options", "Save the message editor font or release channel preference.", USER_OPTIONS_SCHEMA, false),
            new Tool("set_task_execution_engine_state", "Pause or resume all running Open Suite tasks.", TASK_STATE_SCHEMA, false),
            new Tool("get_active_editor_contents", "Read the most recently focused HTTP message editor in the main window.", EMPTY_SCHEMA, true),
            new Tool("set_active_editor_contents", "Replace the contents of the focused editable HTTP message editor.", EDITOR_CONTENT_SCHEMA, false),
            new Tool("url_encode", "Form-URL encode UTF-8 text.", TEXT_SCHEMA, true),
            new Tool("url_decode", "Decode form-URL encoded UTF-8 text.", TEXT_SCHEMA, true),
            new Tool("base64_encode", "Base64 encode UTF-8 text.", TEXT_SCHEMA, true),
            new Tool("base64_decode", "Decode Base64 as UTF-8 text, preserving binary as Base64.", TEXT_SCHEMA, true),
            new Tool("generate_random_string", "Generate random text from the supplied characters.", RANDOM_SCHEMA, true),
            new Tool("create_repeater", "Open an existing HTTP history entry in a new Repeater tab. With send, press Send there and return the response.", HISTORY_REPEATER_SCHEMA, false),
            new Tool("create_repeater_tab", "Open the supplied HTTP/1.1 request in a new Repeater tab. With send, press Send there and return the response.", REPEATER_OPEN_SCHEMA, false),
            new Tool("send_to_intruder", "Open the supplied HTTP/1.1 request as an unsent Intruder tab.", REPEATER_TAB_SCHEMA, false),
            new Tool("send_http1_request", "Send the supplied HTTP/1.1 request to the target and return the response. Sends traffic to a real server; no cookies, redirects or session rules are applied, and the request goes as written.", REPEATER_TAB_SCHEMA, false),
            new Tool("send_http2_request", "Send the supplied HTTP/2 request to the target and return the response. Sends traffic to a real server; no cookies, redirects or session rules are applied.", REPEATER_HTTP2_SCHEMA, false),
            new Tool("set_proxy_intercept_state", "Switch Proxy message interception on or off. While on, the browser's requests wait in Proxy until the user forwards them; switching off forwards what is held.", INTERCEPT_SCHEMA, false),
            new Tool("create_repeater_tab_http2", "Open the supplied HTTP/2 request in a new HTTP/2 Repeater tab. With send, press Send there and return the response.", REPEATER_HTTP2_OPEN_SCHEMA, false),
            new Tool("repeater_list_tabs", "List Repeater's tabs: id, title, group, target, request line, status and how many times each was sent.", EMPTY_SCHEMA, true),
            new Tool("repeater_get_tab", "Read a Repeater tab: its request, its latest response and its status.", TAB_ID_SCHEMA, true),
            new Tool("repeater_send", "Press Send in a Repeater tab, optionally putting a new request in it first, and return the response. Sends traffic to a real server, as the tab's own settings say.", REPEATER_SEND_SCHEMA, false),
            new Tool("repeater_edit_tab", "Change a Repeater tab without sending it: its request, target, protocol or name.", REPEATER_EDIT_SCHEMA, false),
            new Tool("repeater_select_tab", "Open Repeater on this tab.", TAB_ID_SCHEMA, false),
            new Tool("repeater_close_tab", "Close a Repeater tab. The last one stays.", TAB_ID_SCHEMA, false),
            new Tool("repeater_cancel", "Press Cancel in a Repeater tab whose request is still out.", TAB_ID_SCHEMA, false),
            new Tool("compare_responses", "Compare the responses of two history entries and return only what differs: status, body (by JSON field, or by line) and headers.", COMPARE_SCHEMA, true),
            new Tool("mark_traffic", "Mark a history entry as evidence: add notes, set its colour, save it to Organizer.", MARK_SCHEMA, false),
            new Tool("list_accounts", "List the saved test accounts and the sites each is logged in to. Their login values are never shown: where one stands in a message, [login of NAME: ...] is in its place, and a request that holds those words is sent with the value, to that account's site only.", EMPTY_SCHEMA, true),
            new Tool("save_account", "Save the login a history entry was sent with as a test account's, for the site it went to. Saving it again replaces it, as after a new login.", SAVE_ACCOUNT_SCHEMA, false),
            new Tool("send_as_accounts", "Send one request as each of several test accounts, and logged out, and return each status with what differs from the first account's response. The request is a history entry, a Repeater tab, or given as content with its target. Its own login headers are taken out first; a token in its path or body stays. It is sent in the order of the accounts, logged out last, so when it changes or deletes something, name the account that should not be able to first. Sends traffic to a real server.", SEND_AS_SCHEMA, false),
            new Tool("take_screenshot", "Take a picture of Open Suite's window, or of a tool, a Repeater tab or one part of it, and optionally save it as a PNG. Works while the window is behind others.", SCREENSHOT_SCHEMA, false),
            new Tool("open_tool", "Bring a tool to the front, such as proxy, repeater, intruder or logger.", TOOL_NAME_SCHEMA, false),
            new Tool("ui_snapshot", "List Open Suite's windows and the buttons, fields, tables, tabs and menus on show in one, with the ids the other ui tools take.", UI_SNAPSHOT_SCHEMA, true),
            new Tool("ui_click", "Click a part of the window by id, or a place by x and y. Places are pixels of a screenshot at scale 1.", UI_CLICK_SCHEMA, false),
            new Tool("ui_set", "Set a part by id: text for a field, selected for a checkbox, text or index for a combo or tabs, index for a table, tree or list row.", UI_SET_SCHEMA, false),
            new Tool("ui_type", "Type text in a part by id, or where the keyboard is.", UI_TYPE_SCHEMA, false),
            new Tool("ui_key", "Press a key in a part by id, or where the keyboard is. Write it as in ENTER, ctrl SPACE or meta shift F.", UI_KEY_SCHEMA, false),
            new Tool("ui_scroll", "Turn the mouse wheel over a part or a place; a positive number of notches goes down.", UI_SCROLL_SCHEMA, false),
            new Tool("ui_menu", "Choose from the menu bar by name, such as [Repeater, Send all tabs in parallel].", UI_MENU_SCHEMA, false));

    private final HttpServer server;
    private final java.util.concurrent.ExecutorService workers;
    private final SuiteContext context;
    private final Agents agents;
    private final UiControl ui;
    /** Asked before a call that changes something: the agent's name and the tool. Nothing is changed unless it says yes. */
    /** What is asked before a changing call: the agent, the tool, and a line on what this call would do ("" when it needs none). */
    public interface ToolAuthorizer { boolean allow(String agent, String tool, String detail); }

    private volatile ToolAuthorizer toolCallAuthorizer = (agent, tool, detail) -> false;

    public McpServer(SuiteContext context, int port, Agents agents) throws IOException {
        this.context = context;
        this.agents = agents;
        this.ui = new UiControl(context, this::withoutLogins);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 8);
        workers = java.util.concurrent.Executors.newFixedThreadPool(4, Thread.ofVirtual().factory());
        server.setExecutor(workers);
        server.createContext("/mcp", this::handle);
        server.start();
    }

    public String endpoint() { return "http://" + authority() + "/mcp"; }
    public int port() { return server.getAddress().getPort(); }

    /** What is asked before a call that changes something; with none, every such call is refused. */
    public void setToolCallAuthorizer(java.util.function.BiPredicate<String, String> authorizer) {
        setToolCallAuthorizer(authorizer == null ? null : (agent, tool, detail) -> authorizer.test(agent, tool));
    }

    public void setToolCallAuthorizer(ToolAuthorizer authorizer) {
        toolCallAuthorizer = authorizer == null ? (agent, tool, detail) -> false : authorizer;
    }

    /** Whether a tool sends a request to a server outside Open Suite, as opposed to reading or changing what is held here. */
    public static boolean sends(String tool) {
        return tool.equals("send_http1_request") || tool.equals("send_http2_request") || tool.equals("repeater_send")
                || tool.equals("send_as_accounts");
    }

    public static List<String> toolSummaries() {
        return TOOLS.stream().map(tool -> tool.name() + (sends(tool.name()) ? ": sends a request to the target"
                : tool.readOnly() ? ": read-only" : ": changes local state")).toList();
    }

    /** Every tool, in the order they are listed. */
    public static List<String> toolNames() { return TOOLS.stream().map(Tool::name).toList(); }

    /** Whether the tool only reads. */
    public static boolean readOnly(String tool) { return TOOLS.stream().anyMatch(t -> t.name().equals(tool) && t.readOnly()); }

    /** What the tool does, as its listing says. */
    public static String description(String tool) {
        return TOOLS.stream().filter(t -> t.name().equals(tool)).map(Tool::description).findFirst().orElse("");
    }

    private String authority() { return "127.0.0.1:" + server.getAddress().getPort(); }

    @Override public void close() {
        server.stop(0);
        workers.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers = exchange.getRequestHeaders();
            if (!"/mcp".equals(exchange.getRequestURI().getRawPath())) {
                respond(exchange, 404, null);
                return;
            }
            if (!authority().equals(headers.getFirst("Host")) || headers.containsKey("Origin")) {
                respond(exchange, 403, null);
                return;
            }
            String authorization = headers.getFirst("Authorization");
            Agents.Agent agent = authorization != null && authorization.startsWith("Bearer ")
                    ? agents.byToken(authorization.substring("Bearer ".length()).strip()) : null;
            if (agent == null) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                respond(exchange, 401, null);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "POST");
                respond(exchange, 405, null);
                return;
            }
            byte[] data = exchange.getRequestBody().readNBytes(REQUEST_LIMIT + 1);
            if (data.length > REQUEST_LIMIT) {
                respond(exchange, 413, null);
                return;
            }
            Reply reply = dispatch(new String(data, StandardCharsets.UTF_8), headers, agent);
            respond(exchange, reply.status(), reply.body());
        }
    }

    private record Reply(int status, String body) {}

    private Reply dispatch(String body, com.sun.net.httpserver.Headers headers, Agents.Agent agent) {
        JsonValue request;
        try {
            request = JsonValue.parse(body);
        } catch (RuntimeException | StackOverflowError e) {
            return new Reply(400, error("null", -32700, "Parse error"));
        }
        if (!request.isObject() || !body.strip().equals(request.raw())
                || !"2.0".equals(string(request.get("jsonrpc"))) || string(request.get("method")) == null) {
            return new Reply(400, error("null", -32600, "Invalid request"));
        }
        JsonValue id = request.get("id");
        if (id != null && !id.isNumber() && !id.isString()) {
            return new Reply(400, error("null", -32600, "Invalid request ID"));
        }
        String requestId = id == null ? "null" : id.raw();
        JsonValue params = request.get("params");
        String method = request.get("method").asString();
        String metaVersion = protocolVersion(request);
        String headerVersion = headers.getFirst("MCP-Protocol-Version");
        boolean modern = metaVersion != null || MODERN_VERSION.equals(headerVersion) || "server/discover".equals(method);
        if (modern) {
            String name = routedName(request);
            if (metaVersion == null || !metaVersion.equals(headerVersion) || !method.equals(headers.getFirst("Mcp-Method"))
                    || (requiresName(method) && (name == null || !name.equals(decodeHeaderName(headers.getFirst("Mcp-Name")))))) {
                return new Reply(400, error(requestId, -32020, "Header mismatch"));
            }
            if (!MODERN_VERSION.equals(metaVersion)) return unsupportedVersion(requestId, metaVersion);
        } else if (headerVersion != null && !VERSIONS.contains(headerVersion)) {
            return unsupportedVersion(requestId, headerVersion);
        }
        if (id == null) return new Reply(202, null);
        String result = switch (method) {
            case "server/discover" -> "{\"supportedVersions\":" + SUPPORTED_VERSIONS
                    + ",\"capabilities\":{\"tools\":{}}," + CACHE_HINTS + "}";
            case "initialize" -> modern ? null : initialize(params);
            case "ping" -> modern ? null : "{}";
            case "tools/list" -> "{\"tools\":[" + toolList(agent) + "]" + (modern ? "," + CACHE_HINTS : "") + "}";
            case "tools/call" -> call(params, agent);
            default -> null;
        };
        if (result == null) return new Reply(modern ? 404 : 200, error(requestId, -32601, "Method not found"));
        if (modern) {
            String metadata = "\"resultType\":\"complete\",\"_meta\":{\"io.modelcontextprotocol/serverInfo\":" + SERVER_INFO + "}";
            result = "{" + metadata + (result.equals("{}") ? "}" : "," + result.substring(1));
        }
        return new Reply(200, "{\"jsonrpc\":\"2.0\",\"id\":" + requestId + ",\"result\":" + result + "}");
    }

    static String protocolVersion(JsonValue request) {
        var params = request.get("params");
        var meta = params == null ? null : params.get("_meta");
        return meta == null ? null : string(meta.get("io.modelcontextprotocol/protocolVersion"));
    }

    static String routedName(JsonValue request) {
        var params = request.get("params");
        if (params == null) return null;
        return string(params.get("resources/read".equals(string(request.get("method"))) ? "uri" : "name"));
    }

    static boolean requiresName(String method) {
        return Set.of("tools/call", "resources/read", "prompts/get").contains(method);
    }

    private static String decodeHeaderName(String header) {
        if (header == null || !header.startsWith("=?base64?") || !header.endsWith("?=")) return header;
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(
                    Base64.getDecoder().decode(header.substring(9, header.length() - 2)))).toString();
        } catch (IllegalArgumentException | java.nio.charset.CharacterCodingException e) {
            return null;
        }
    }

    private static Reply unsupportedVersion(String id, String version) {
        return new Reply(400, """
                {"jsonrpc":"2.0","id":%s,"error":{"code":-32022,"message":"Unsupported protocol version",
                "data":{"supported":%s,"requested":%s}}}
                """.formatted(id, SUPPORTED_VERSIONS, Json.quote(version)));
    }

    private static String initialize(JsonValue params) {
        String requested = params == null ? null : string(params.get("protocolVersion"));
        String version = requested != null && VERSIONS.contains(requested) ? requested : VERSION;
        return """
                {"protocolVersion":"%s","capabilities":{"tools":{}},
                 "serverInfo":{"name":"open-suite","version":"1.0.0"}}
                """.formatted(version);
    }

    /** The tools this agent may use, as the listing gives them. */
    private static String toolList(Agents.Agent agent) {
        return String.join(",", TOOLS.stream().filter(t -> agent.mayUse(t.name())).map(Tool::definition).toList());
    }

    private String call(JsonValue params, Agents.Agent agent) { return withoutLogins(answerTo(params, agent)); }

    private String answerTo(JsonValue params, Agents.Agent agent) {
        JsonValue arguments = params == null ? null : params.get("arguments");
        if (arguments != null && !arguments.isObject()) return toolError("Expected an object for arguments.");
        String name = params == null ? null : string(params.get("name"));
        if (name == null) return toolError("Missing tool name.");
        Tool definition = TOOLS.stream().filter(tool -> tool.name().equals(name)).findFirst().orElse(null);
        if (definition == null) return toolError("Unknown tool.");
        if (agents.refused(agent)) {
            agents.record(agent, name, "Refused: paused");
            return toolError("This agent is paused in Open Suite.");
        }
        if (!agent.mayUse(name)) {
            agents.record(agent, name, "Refused: tool switched off");
            return toolError("This tool is switched off for this agent in Open Suite.");
        }
        // A tab is read before the person is asked, and only worked on after a yes while it still is as they were shown it.
        opensuite.core.RepeaterControl.TabInfo tab = null;
        Step step = null;
        if (!definition.readOnly()) {
            String about;
            try {
                if (opensToSend(name, arguments) && !agent.mayUse("repeater_send"))
                    throw new Refused("repeater_send is switched off for this agent in Open Suite, so a tab can only be opened without send.");
                tab = askedTab(name, arguments);
                step = step(name, arguments);
                about = step != null ? step.about() : tab == null ? detail(name, arguments) : aboutTab(name, arguments, tab);
            } catch (Refused | IllegalArgumentException e) {
                String why = e instanceof Refused ? e.getMessage() : "Invalid tool arguments.";
                agents.record(agent, name, "Refused: " + why);
                return toolError(why);
            }
            boolean allowed;
            try {
                allowed = agent.fullControl() || toolCallAuthorizer.allow(agent.name(), name, about);
            } catch (RuntimeException e) {
                allowed = false;
            }
            if (!allowed) {
                agents.record(agent, name, "Denied");
                return toolError(sends(name) ? "User denied this request." : "User denied this local change.");
            }
        }
        agents.record(agent, name, "Done");
        try {
            return switch (name) {
                case "get_http_traffics" -> page(arguments, context.store().all(), McpServer::httpRow,
                        (entry, filter) -> McpContent.matches(filter, entry.request()) || McpContent.matches(filter, entry.response()));
                case "get_websocket_traffics" -> page(arguments, context.wsStore().all(), McpServer::webSocketRow,
                        (frame, filter) -> McpContent.matches(filter, frame));
                case "get_http_traffic" -> httpDetails(arguments);
                case "get_websocket_traffic" -> webSocketDetails(arguments);
                case "get_organizer_items" -> page(arguments, context.organizer().all(), McpServer::organizerRow,
                        (item, filter) -> McpContent.matches(filter, item.request) || McpContent.matches(filter, item.response),
                        usesCount(arguments) ? McpServer::organizerFields : null);
                case "get_organizer_item" -> organizerDetails(arguments);
                case "get_proxy_http_history", "get_proxy_http_history_regex" ->
                        page(compatPage(arguments, name.endsWith("_regex")), context.store().all(), McpServer::httpRow,
                                (entry, filter) -> McpContent.matches(filter, entry.request()) || McpContent.matches(filter, entry.response()),
                                entry -> exchangeFields(entry.request(), entry.response()));
                case "get_proxy_websocket_history", "get_proxy_websocket_history_regex" ->
                        page(compatPage(arguments, name.endsWith("_regex")), context.wsStore().all(), McpServer::webSocketRow,
                                (frame, filter) -> McpContent.matches(filter, frame),
                                frame -> "\"payload\":" + framePayload(frame));
                case "get_organizer_items_regex" ->
                        page(compatPage(arguments, true), context.organizer().all(), McpServer::organizerRow,
                                (item, filter) -> McpContent.matches(filter, item.request) || McpContent.matches(filter, item.response),
                                McpServer::organizerFields);
                case "get_scanner_issues" -> page(arguments, context.issues(), McpServer::issueRow,
                        (issue, filter) -> false, usesCount(arguments) ? McpServer::issueFields : null);
                case "get_scanner_issue" -> issueDetails(arguments);
                case "generate_collaborator_payload" -> generateCollaboratorPayload(arguments);
                case "get_collaborator_interactions" -> collaboratorInteractions(arguments);
                case "output_project_options" -> projectOptions(arguments);
                case "output_user_options" -> userOptions(arguments);
                case "set_project_options" -> setProjectOptions(arguments);
                case "set_user_options" -> setUserOptions(arguments);
                case "set_task_execution_engine_state" -> setTaskExecutionState(arguments);
                case "get_active_editor_contents" -> activeEditorContents(arguments);
                case "set_active_editor_contents" -> setActiveEditorContents(arguments);
                case "url_encode" -> textResult(java.net.URLEncoder.encode(textArgument(arguments), StandardCharsets.UTF_8));
                case "url_decode" -> textResult(java.net.URLDecoder.decode(textArgument(arguments), StandardCharsets.UTF_8));
                case "base64_encode" -> textResult(Base64.getEncoder().encodeToString(textArgument(arguments).getBytes(StandardCharsets.UTF_8)));
                case "base64_decode" -> toolResult(McpContent.payload(Base64.getDecoder().decode(textArgument(arguments)), StandardCharsets.UTF_8));
                case "generate_random_string" -> randomString(arguments);
                case "create_repeater" -> createRepeater(arguments);
                case "create_repeater_tab" -> createRepeaterTab(arguments);
                case "repeater_list_tabs" -> repeaterTabs(arguments);
                case "repeater_get_tab" -> repeaterTab(arguments);
                case "repeater_send" -> repeaterSend(arguments, tab);
                case "repeater_edit_tab" -> repeaterEdit(arguments, tab);
                case "repeater_select_tab" -> repeaterStep(arguments, (c, id) -> { openRepeater(); return c.select(id); }, "selected");
                case "repeater_close_tab" -> repeaterStep(arguments, opensuite.core.RepeaterControl::close, "closed");
                case "repeater_cancel" -> repeaterStep(arguments, opensuite.core.RepeaterControl::cancel, "cancelled");
                case "take_screenshot" -> screenshot(arguments);
                case "open_tool" -> openTool(arguments);
                case "ui_snapshot" -> uiSnapshot(arguments);
                case "ui_click" -> uiClick(arguments);
                case "ui_set" -> uiSet(arguments);
                case "ui_type" -> uiType(arguments);
                case "ui_key" -> uiKey(arguments);
                case "ui_scroll" -> uiScroll(arguments);
                case "ui_menu" -> uiMenu(arguments);
                case "compare_responses" -> compareResponses(arguments);
                case "list_accounts" -> listAccounts(arguments);
                case "mark_traffic", "save_account", "send_as_accounts" -> step.run().get();
                case "send_http1_request" -> sendRequest(http1Target(arguments), opensuite.core.HttpMode.HTTP_1);
                case "send_http2_request" -> sendRequest(http2Target(arguments), opensuite.core.HttpMode.HTTP_2);
                case "send_to_intruder" -> createDraft(arguments, "intruder");
                case "set_proxy_intercept_state" -> setInterceptState(arguments);
                case "create_repeater_tab_http2" -> createRepeaterHttp2Tab(arguments);
                default -> toolError("Unknown tool.");
            };
        } catch (Refused | UiControl.Refused e) {
            return toolError(e.getMessage());
        } catch (IllegalArgumentException e) {
            return toolError("Invalid tool arguments.");
        }
    }

    private static String string(JsonValue value) {
        return value != null && value.isString() ? value.asString() : null;
    }

    private String projectOptions(JsonValue arguments) {
        requireEmpty(arguments);
        var settings = context.settings();
        return toolResult("""
                {"project_options":{"keepAuditBodies":%s,"bodyCapBytes":%d,"auditMemoryBytes":%d,
                "webSocketMemoryBytes":%d,"logOutOfScope":%s,"advancedScopeEditor":%s,
                "targetScope":{"include":[%s],"exclude":[%s]}}}
                """.formatted(opensuite.core.ProjectOptions.keepAuditBodies(settings),
                opensuite.core.ProjectOptions.bodyCapBytes(settings), opensuite.core.ProjectOptions.auditMemoryBytes(settings),
                opensuite.core.ProjectOptions.wsMemoryBytes(settings), opensuite.core.ProjectOptions.logOutOfScope(settings),
                settings.getBool(opensuite.core.ProjectOptions.SCOPE_ADVANCED, false),
                scopeRules(context.scope().include()), scopeRules(context.scope().exclude())).strip());
    }

    private static String scopeRules(java.util.List<opensuite.core.Scope.Rule> rules) {
        var result = new java.util.StringJoiner(",");
        for (var rule : rules) {
            result.add("{\"enabled\":" + rule.enabled + ",\"protocol\":" + Json.quote(rule.protocol == null ? "" : rule.protocol)
                    + ",\"host\":" + Json.quote(rule.host == null ? "" : rule.host)
                    + ",\"port\":" + Json.quote(rule.port == null ? "" : rule.port)
                    + ",\"file\":" + Json.quote(rule.file == null ? "" : rule.file)
                    + ",\"prefix\":" + (rule.prefix == null ? "null" : Json.quote(rule.prefix))
                    + ",\"subdomains\":" + rule.subdomains + "}");
        }
        return result.toString();
    }

    private String userOptions(JsonValue arguments) {
        requireEmpty(arguments);
        var settings = context.settings();
        return toolResult("""
                {"user_options":{"editorFont":%s,"releaseChannel":%s}}
                """.formatted(Json.quote(settings.get("editor.font", "Monospaced " + opensuite.ui.Theme.FONT_SIZE + "pt")),
                Json.quote(settings.get("updates.channel", "Stable"))).strip());
    }

    private static void requireEmpty(JsonValue arguments) {
        if (arguments != null && !arguments.keys().isEmpty()) throw new IllegalArgumentException();
    }

    private String setProjectOptions(JsonValue arguments) {
        if (arguments == null || arguments.keys().isEmpty()) throw new IllegalArgumentException();
        Set<String> keys = arguments.keys();
        Set<String> allowed = Set.of("advancedScopeEditor", "keepAuditBodies", "bodyCapBytes",
                "auditMemoryBytes", "webSocketMemoryBytes", "logOutOfScope");
        if (!allowed.containsAll(keys)) throw new IllegalArgumentException();
        var settings = context.settings();
        Boolean advanced = optionalBoolean(arguments, "advancedScopeEditor");
        Boolean keepAudit = optionalBoolean(arguments, "keepAuditBodies");
        Boolean logOutOfScope = optionalBoolean(arguments, "logOutOfScope");
        Integer bodyCapKb = optionalBytesInUnits(arguments, "bodyCapBytes", 0, 1_073_741_824, 1024, 1024);
        Integer auditMemoryMb = optionalBytesInUnits(arguments, "auditMemoryBytes", 1_048_576, 1_073_741_824,
                1_048_576, 1_048_576);
        Integer websocketMemoryMb = optionalBytesInUnits(arguments, "webSocketMemoryBytes", 1_048_576, 1_073_741_824,
                1_048_576, 1_048_576);
        if (advanced != null) settings.setBool(opensuite.core.ProjectOptions.SCOPE_ADVANCED, advanced);
        if (keepAudit != null) settings.setBool(opensuite.core.ProjectOptions.KEEP_AUDIT_BODIES, keepAudit);
        if (bodyCapKb != null) settings.setInt(opensuite.core.ProjectOptions.BODY_CAP_KB, bodyCapKb);
        if (auditMemoryMb != null) settings.setInt(opensuite.core.ProjectOptions.AUDIT_MEMORY_MB, auditMemoryMb);
        if (websocketMemoryMb != null) settings.setInt(opensuite.core.ProjectOptions.WS_MEMORY_MB, websocketMemoryMb);
        if (logOutOfScope != null) settings.setBool(opensuite.core.ProjectOptions.LOG_OUT_OF_SCOPE, logOutOfScope);
        return projectOptions(null);
    }

    private static Boolean optionalBoolean(JsonValue arguments, String field) {
        JsonValue value = arguments.get(field);
        if (value == null) return null;
        if (!value.isBoolean()) throw new IllegalArgumentException();
        return value.asBoolean();
    }

    private static Integer optionalBytesInUnits(JsonValue arguments, String field, int minimum, int maximum,
                                                 int multiple, int unit) {
        JsonValue value = arguments.get(field);
        if (value == null) return null;
        if (!value.isNumber()) throw new IllegalArgumentException();
        int bytes = Integer.parseInt(value.raw());
        if (bytes < minimum || bytes > maximum || bytes % multiple != 0) throw new IllegalArgumentException();
        return bytes / unit;
    }

    private String setUserOptions(JsonValue arguments) {
        if (arguments == null) throw new IllegalArgumentException();
        Set<String> keys = arguments.keys();
        Set<String> allowed = Set.of("editorFontFamily", "editorFontSize", "releaseChannel");
        boolean hasFamily = keys.contains("editorFontFamily"), hasSize = keys.contains("editorFontSize");
        String channel = string(arguments.get("releaseChannel"));
        if (keys.isEmpty() || !allowed.containsAll(keys) || hasFamily != hasSize
                || (!hasFamily && channel == null) || (keys.contains("releaseChannel") && channel == null)
                || (channel != null && !Set.of("Stable", "Early Adopter").contains(channel))) {
            throw new IllegalArgumentException();
        }
        String font = null;
        if (hasFamily) {
            int size = integer(arguments, "editorFontSize", 0);
            String family = string(arguments.get("editorFontFamily"));
            if (size < 6 || size > 40 || family == null) throw new IllegalArgumentException();
            for (String candidate : java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()) {
                if (candidate.equalsIgnoreCase(family)) {
                    font = candidate + " " + size + "pt";
                    break;
                }
            }
            if (font == null) return toolError("Editor font family is not installed.");
        }
        if (font != null) context.settings().set("editor.font", font);
        if (channel != null) context.settings().set("updates.channel", channel);
        return userOptions(null);
    }

    private String activeEditorContents(JsonValue arguments) {
        requireEmpty(arguments);
        var read = new java.util.concurrent.FutureTask<String>(() -> {
            var frame = context.frame();
            var focus = frame == null ? null : frame.getMostRecentFocusOwner();
            for (var component = focus; component != null; component = component.getParent()) {
                if (component instanceof opensuite.ui.MessageEditor editor) {
                    return toolResult("{\"message\":" + McpContent.message(editor.message()) + "}");
                }
            }
            return toolError("No focused HTTP message editor.");
        });
        javax.swing.SwingUtilities.invokeLater(read);
        try {
            return read.get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return toolError("Editor read interrupted.");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            return toolError("Could not read the active editor.");
        } finally {
            read.cancel(false);
        }
    }

    private String setActiveEditorContents(JsonValue arguments) {
        if (arguments == null || !arguments.keys().equals(Set.of("text")) || string(arguments.get("text")) == null) {
            throw new IllegalArgumentException();
        }
        String text = withLogins(arguments.get("text").asString(), null);   // an editor has no site of its own
        var write = new java.util.concurrent.FutureTask<String>(() -> {
            var editor = focusedMessageEditor();
            if (editor == null) return toolError("No focused HTTP message editor.");
            if (!editor.replaceMessageText(text)) return toolError("The focused HTTP message editor is read-only.");
            return toolResult("{\"updated\":true,\"length\":" + text.length() + "}");
        });
        javax.swing.SwingUtilities.invokeLater(write);
        try {
            return write.get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return toolError("Editor update interrupted.");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            return toolError("Could not update the active editor.");
        } finally {
            write.cancel(false);
        }
    }

    private String setTaskExecutionState(JsonValue arguments) {
        if (arguments == null || !arguments.keys().equals(Set.of("running"))
                || arguments.get("running") == null || !arguments.get("running").isBoolean()) {
            throw new IllegalArgumentException();
        }
        boolean running = arguments.get("running").asBoolean();
        boolean changed = running ? context.resumeAllTasks() : context.pauseAllTasks();
        if (!changed) return toolError("The task dashboard is not available in this session.");
        return toolResult("{\"running\":" + running + "}");
    }

    private String setInterceptState(JsonValue arguments) {
        if (arguments == null || !arguments.keys().equals(Set.of("intercepting"))
                || arguments.get("intercepting") == null || !arguments.get("intercepting").isBoolean()) {
            throw new IllegalArgumentException();
        }
        boolean on = arguments.get("intercepting").asBoolean();
        Boolean now = context.switchIntercept(on);
        if (now == null) return toolError("The Proxy tool is not available in this session.");
        return toolResult("{\"intercepting\":" + now + "}");
    }

    private opensuite.ui.MessageEditor focusedMessageEditor() {
        var frame = context.frame();
        var focus = frame == null ? null : frame.getMostRecentFocusOwner();
        for (var component = focus; component != null; component = component.getParent()) {
            if (component instanceof opensuite.ui.MessageEditor editor) return editor;
        }
        return null;
    }

    private static <T> String page(JsonValue arguments, List<T> entries, java.util.function.Function<T, String> row) {
        return page(arguments, entries, row, (entry, filter) -> false);
    }

    private static <T> String page(JsonValue arguments, List<T> entries, java.util.function.Function<T, String> row,
                                   java.util.function.BiPredicate<T, java.util.function.Predicate<String>> contentFilter) {
        return page(arguments, entries, row, contentFilter, null);
    }

    private static <T> String page(JsonValue arguments, List<T> entries, java.util.function.Function<T, String> row,
                                   java.util.function.BiPredicate<T, java.util.function.Predicate<String>> contentFilter,
                                   java.util.function.Function<T, String> details) {
        if (arguments != null && (!Set.of("offset", "limit", "count", "search", "regex", "searchContent").containsAll(arguments.keys())
                || (usesCount(arguments) && arguments.keys().contains("limit")))) {
            throw new IllegalArgumentException();
        }
        int offset = integer(arguments, "offset", 0);
        int limit = integer(arguments, usesCount(arguments) ? "count" : "limit", 50);
        if (offset < 0 || limit < 1 || limit > 200) throw new IllegalArgumentException();
        JsonValue searchValue = arguments == null ? null : arguments.get("search");
        if (searchValue != null && !searchValue.isString()) throw new IllegalArgumentException();
        String search = searchValue == null ? "" : searchValue.asString();
        JsonValue regex = arguments == null ? null : arguments.get("regex");
        if (regex != null && !regex.isBoolean()) throw new IllegalArgumentException();
        JsonValue searchContent = arguments == null ? null : arguments.get("searchContent");
        if (searchContent != null && !searchContent.isBoolean()) throw new IllegalArgumentException();
        boolean inspectContent = searchContent != null && searchContent.asBoolean();
        var filter = McpSearch.filter(search, regex != null && regex.asBoolean());
        var items = new java.util.StringJoiner(",");
        int total = search.isEmpty() ? entries.size() : 0;
        int first = search.isEmpty() ? Math.min(offset, entries.size()) : 0;
        int end = search.isEmpty() ? first + Math.min(limit, entries.size() - first) : entries.size();
        int returned = 0;
        for (int index = first; index < end; index++) {
            T entry = entries.get(index);
            String metadata = row.apply(entry);
            if (!search.isEmpty()) {
                if (!filter.test(metadata) && (!inspectContent || !contentFilter.test(entry, filter))) continue;
                if (total++ < offset || returned == limit) continue;
            }
            String item = "{\"index\":" + index + "," + metadata.substring(1);
            if (details != null) item = item.substring(0, item.length() - 1) + "," + details.apply(entry) + "}";
            items.add(item);
            returned++;
        }
        long nextOffset = (long) offset + returned;
        String next = nextOffset < total ? Long.toString(nextOffset) : "null";
        return toolResult("{\"items\":[" + items + "],\"total\":" + total + ",\"nextOffset\":" + next + "}");
    }

    private static boolean usesCount(JsonValue arguments) {
        return arguments != null && arguments.keys().contains("count");
    }

    private static JsonValue compatPage(JsonValue arguments, boolean regex) {
        int count = integer(arguments, "count", 0);
        int offset = integer(arguments, "offset", -1);
        if (count < 1 || offset < 0 || !arguments.keys().equals(regex ? Set.of("count", "offset", "regex")
                : Set.of("count", "offset"))) throw new IllegalArgumentException();
        String pattern = regex ? string(arguments.get("regex")) : "";
        if (pattern == null) throw new IllegalArgumentException();
        return JsonValue.parse("{\"offset\":" + offset + ",\"limit\":" + count
                + ",\"search\":" + Json.quote(pattern) + ",\"regex\":" + regex + ",\"searchContent\":true}");
    }

    private static String exchangeFields(opensuite.core.HttpMessage request, opensuite.core.HttpMessage response) {
        return "\"request\":" + McpContent.message(request) + ",\"response\":" + McpContent.message(response);
    }

    private static String organizerFields(opensuite.organizer.OrganizerItem item) {
        return exchangeFields(item.request, item.response) + ",\"notes\":" + Json.quote(item.notes);
    }

    private static String framePayload(opensuite.core.WebSocketMessage frame) {
        var charset = frame.op == opensuite.core.WebSocketMessage.Op.TEXT ? StandardCharsets.UTF_8 : null;
        return McpContent.payload(frame.payload(), charset);
    }

    private String httpDetails(JsonValue arguments) {
        int id = requiredInteger(arguments, "id", 1);
        for (var entry : context.store().all()) {
            if (entry.number() == id) {
                return toolResult("""
                        {"id":%d,"request":%s,"response":%s,"bodyDropped":%s,"bodyTruncated":%s}
                        """.formatted(id, McpContent.message(entry.request()), McpContent.message(entry.response()),
                        entry.bodyDropped(), entry.bodyTruncated()).strip());
            }
        }
        return toolError("No HTTP history entry found for this ID.");
    }

    private String webSocketDetails(JsonValue arguments) {
        int index = requiredInteger(arguments, "index", 0);
        var frame = context.wsStore().get(index);
        if (frame == null) return toolError("No WebSocket frame found for this index.");
        return toolResult("{\"index\":" + index + ",\"frame\":" + webSocketRow(frame)
                + ",\"payload\":" + framePayload(frame) + "}");
    }

    private static String organizerRow(opensuite.organizer.OrganizerItem item) {
        return """
                {"caption":%s,"collection":%s,"status":%s,"host":%s,"path":%s,"time":%d}
                """.formatted(Json.quote(item.caption), Json.quote(item.collection()), Json.quote(item.statusLabel()),
                Json.quote(item.host()), Json.quote(item.path()), item.time).strip();
    }

    private static String issueRow(opensuite.core.Issue issue) {
        var service = issue.service();
        return """
                {"title":%s,"severity":%s,"confidence":%s,"origin":%s,"path":%s,"time":%d}
                """.formatted(Json.quote(issue.title()), Json.quote(issue.severityLabel()), Json.quote(issue.confidence().label()),
                Json.quote(service == null ? "" : service.url()), Json.quote(issue.path()), issue.time()).strip();
    }

    private String issueDetails(JsonValue arguments) {
        int index = requiredInteger(arguments, "index", 0);
        var issues = context.issues();
        if (index >= issues.size()) return toolError("No scanner finding found for this index.");
        var issue = issues.get(index);
        return toolResult("{\"index\":" + index + ",\"issue\":" + issueRow(issue) + "," + issueFields(issue) + "}");
    }

    private static String issueFields(opensuite.core.Issue issue) {
        String tags = String.join(",", issue.tags().stream().map(Json::quote).toList());
        return """
                "detail":%s,"background":%s,"remediation":%s,
                "references":%s,"cwe":%d,"wasc":%d,"tags":[%s],"falsePositive":%s
                """.formatted(Json.quote(issue.detail()), Json.quote(issue.background()),
                Json.quote(issue.remediation()), Json.quote(issue.references()), issue.cwe(), issue.wasc(), tags,
                issue.falsePositive()).strip();
    }

    static String interactionRow(opensuite.oast.Interaction interaction) {
        return """
                {"protocol":%s,"remoteAddress":%s,"timestamp":%s,"queryType":%s,"receivedAt":%d}
                """.formatted(Json.quote(interaction.protocol()), Json.quote(interaction.remoteAddress()),
                Json.quote(interaction.timestamp()), Json.quote(interaction.queryType()), interaction.receivedAt()).strip();
    }

    private String generateCollaboratorPayload(JsonValue arguments) {
        if (arguments != null && (!arguments.isObject()
                || arguments.keys().stream().anyMatch(key -> !key.equals("customData")))) throw new IllegalArgumentException();
        String customData = arguments == null ? null : string(arguments.get("customData"));
        if (arguments != null && arguments.get("customData") != null && customData == null) throw new IllegalArgumentException();
        String host = context.collaborator().payloadHost(customData);
        if (host == null) return toolError("Collaborator is not running. Start it in the Collaborator tab first.");
        String label = host.substring(0, host.indexOf('.'));
        String correlation = context.collaborator().correlationId();
        String payloadId = label.startsWith(correlation) ? label.substring(correlation.length()) : label;
        String server = host.substring(host.indexOf('.') + 1);
        return toolResult("{\"payload\":" + Json.quote("http://" + host + "/") + ",\"payloadId\":"
                + Json.quote(payloadId) + ",\"collaboratorServer\":" + Json.quote(server) + "}");
    }

    private String collaboratorInteractions(JsonValue arguments) {
        Set<String> allowed = Set.of("payloadId", "offset", "limit", "count");
        if (arguments != null && (!arguments.isObject()
                || arguments.keys().stream().anyMatch(key -> !allowed.contains(key)))) throw new IllegalArgumentException();
        String payloadId = arguments == null ? null : string(arguments.get("payloadId"));
        if (arguments != null && arguments.get("payloadId") != null && (payloadId == null || payloadId.isBlank())) {
            throw new IllegalArgumentException();
        }
        boolean count = usesCount(arguments);
        if (count && arguments.keys().contains("limit")) throw new IllegalArgumentException();
        int offset = integer(arguments, "offset", 0);
        int limit = integer(arguments, count ? "count" : "limit", 50);
        if (offset < 0 || limit < 1 || limit > 200) throw new IllegalArgumentException();
        String correlation = context.collaborator().correlationId();
        List<opensuite.oast.Interaction> interactions = context.collaborator().interactions();
        if (payloadId != null) {
            String host = payloadId;
            int scheme = host.indexOf("://");
            if (scheme >= 0) host = host.substring(scheme + 3);
            int slash = host.indexOf('/');
            if (slash >= 0) host = host.substring(0, slash);
            int dot = host.indexOf('.');
            if (dot >= 0) host = host.substring(0, dot);
            String nonce = host.startsWith(correlation) && !correlation.isEmpty()
                    ? host.substring(correlation.length()) : host;
            String targetNonce = nonce;
            interactions = interactions.stream().filter(interaction -> interaction.nonce(correlation).equals(targetNonce)).toList();
        }
        String normalized = "{\"offset\":" + offset + ",\"limit\":" + limit + "}";
        return page(JsonValue.parse(normalized), interactions, McpServer::interactionRow,
                (interaction, filter) -> false, McpServer::interactionDetails);
    }

    private static String interactionDetails(opensuite.oast.Interaction interaction) {
        return "\"fullId\":" + Json.quote(interaction.fullId())
                + ",\"rawRequest\":" + Json.quote(interaction.rawRequest())
                + ",\"rawResponse\":" + Json.quote(interaction.rawResponse());
    }

    private String organizerDetails(JsonValue arguments) {
        int index = requiredInteger(arguments, "index", 0);
        var items = context.organizer().all();
        if (index >= items.size()) return toolError("No Organizer item found for this index.");
        var item = items.get(index);
        return toolResult("{\"index\":" + index + ",\"item\":" + organizerRow(item) + "," + organizerFields(item) + "}");
    }

    private static String textArgument(JsonValue arguments) {
        if (arguments == null) throw new IllegalArgumentException();
        String text = string(arguments.get("text"));
        String content = string(arguments.get("content"));
        if ((text == null) == (content == null)
                || !(arguments.keys().equals(Set.of("text")) || arguments.keys().equals(Set.of("content")))) {
            throw new IllegalArgumentException();
        }
        text = text != null ? text : content;
        return text;
    }

    private static String randomString(JsonValue arguments) {
        int length = integer(arguments, "length", 0);
        String characters = arguments == null ? null : string(arguments.get("characters"));
        String characterSet = arguments == null ? null : string(arguments.get("characterSet"));
        if (length < 1 || length > 65_536 || ((characters == null) == (characterSet == null))
                || (characters != null && characters.isEmpty()) || (characterSet != null && characterSet.isEmpty())
                || !(arguments.keys().equals(Set.of("length", "characters"))
                || arguments.keys().equals(Set.of("length", "characterSet")))) throw new IllegalArgumentException();
        characters = characters != null ? characters : characterSet;
        int[] alphabet = characters.codePoints().toArray();
        var random = new SecureRandom();
        var text = new StringBuilder(length);
        for (int i = 0; i < length; i++) text.appendCodePoint(alphabet[random.nextInt(alphabet.length)]);
        return textResult(text.toString());
    }

    private static String textResult(String text) {
        return toolResult("{\"text\":" + Json.quote(text) + "}");
    }

    private static int requiredInteger(JsonValue arguments, String field, int minimum) {
        int value = integer(arguments, field, -1);
        if (value < minimum || !arguments.keys().equals(Set.of(field))) throw new IllegalArgumentException();
        return value;
    }

    private static int integer(JsonValue arguments, String field, int fallback) {
        JsonValue value = arguments == null ? null : arguments.get(field);
        if (value == null) return fallback;
        if (!value.isNumber()) throw new IllegalArgumentException();
        return Integer.parseInt(value.raw());
    }

    private static String httpRow(opensuite.core.LogEntry entry) {
        var service = entry.service();
        return """
                {"id":%d,"tool":%s,"method":%s,"origin":%s,"path":%s,"status":%d,"responseBytes":%d,"time":%d}
                """.formatted(entry.number(), Json.quote(entry.tool()), Json.quote(entry.method()),
                Json.quote(service == null ? "" : service.url()), Json.quote(entry.requestPath()),
                entry.status(), entry.responseLen(), entry.time().getTime()).strip().replaceFirst("}$", java.util.regex.Matcher.quoteReplacement(marks(entry) + "}"));
    }

    /** An entry's notes and colour, when it has any. */
    private static String marks(opensuite.core.LogEntry entry) {
        return (entry.notes().isBlank() ? "" : ",\"notes\":" + Json.quote(entry.notes()))
                + (entry.highlight().isBlank() ? "" : ",\"highlight\":" + Json.quote(entry.highlight()));
    }

    private static String webSocketRow(opensuite.core.WebSocketMessage frame) {
        return """
                {"connectionId":%d,"host":%s,"direction":%s,"opcode":%s,"payloadBytes":%d,"time":%d}
                """.formatted(frame.connectionId, Json.quote(frame.host), Json.quote(frame.direction.name()),
                Json.quote(frame.op.name()), frame.length(), frame.time).strip();
    }

    private String createRepeater(JsonValue arguments) {
        int id = integer(arguments, "id", -1);
        if (id < 1) throw new IllegalArgumentException();
        only(arguments, "id", "send", "timeoutSeconds");
        Target t = historyTarget(id);
        if (t == null) return toolError("No HTTP request found for this history ID.");
        return openInRepeater(t, null, arguments, "\"historyId\":" + id);
    }

    /** The request of a history entry, or null when there is none. */
    private Target historyTarget(int id) {
        var entry = entry(id);
        return entry == null || entry.request() == null || entry.service() == null ? null : new Target(entry.service(), entry.request(), "History #" + id);
    }

    private opensuite.core.LogEntry entry(int id) {
        for (var entry : context.store().all()) if (entry.number() == id) return entry;
        return null;
    }

    private String createRepeaterTab(JsonValue arguments) {
        return openInRepeater(http1Target(without(arguments, "send", "timeoutSeconds")), null, arguments, null);
    }

    /** A request to open or send: where, what, and the name a tab for it is given. */
    private record Target(opensuite.core.HttpService service, opensuite.core.HttpMessage request, String caption) {}

    /** Open the supplied request, unsent, in the named tool ("repeater" or "intruder"). */
    private String createDraft(JsonValue arguments, String tool) {
        Target t = http1Target(arguments);
        context.sendTo(tool, t.service(), t.request(), null, t.caption());
        return toolResult("{\"status\":\"queued\",\"target\":" + Json.quote(t.service().url()) + "}");
    }

    private Target http1Target(JsonValue arguments) {
        if (arguments == null || !arguments.keys().containsAll(Set.of("content", "targetHostname", "targetPort", "usesHttps"))
                || arguments.keys().stream().anyMatch(key -> !Set.of("content", "targetHostname", "targetPort", "usesHttps", "tabName").contains(key))) {
            throw new IllegalArgumentException();
        }
        String host = string(arguments.get("targetHostname"));
        String content = string(arguments.get("content"));
        JsonValue portValue = arguments.get("targetPort");
        JsonValue secureValue = arguments.get("usesHttps");
        JsonValue nameValue = arguments.get("tabName");
        if (host == null || content == null || !portValue.isNumber() || !secureValue.isBoolean()
                || (nameValue != null && !nameValue.isString())) throw new IllegalArgumentException();
        int port = Integer.parseInt(portValue.raw());
        boolean secure = secureValue.asBoolean();
        String caption = nameValue == null ? null : nameValue.asString();
        if (host.isBlank() || port < 1 || port > 65535 || host.contains("/") || host.contains("\\")
                || host.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("Invalid target.");
        }
        var service = new opensuite.core.HttpService(host, port, secure);
        return new Target(service, new opensuite.core.HttpMessage(withLogins(content, service).getBytes(StandardCharsets.UTF_8)), caption);
    }

    /** The most of a request shown to the person asked, in characters; the rest is counted, so nothing is hidden without saying so. */
    static final int MOST_SHOWN = 4000;

    /**
     * For a send, and for a Repeater tab that is opened to be sent, where it goes and the whole request (its headers and body, cut at
     * {@link #MOST_SHOWN} with the rest counted), and a note when its Host header names somewhere other than the target, so the person
     * asked sees what they allow; "" for any other tool. A call on a tab that is there already is told by {@link #aboutTab}.
     */
    private String detail(String tool, JsonValue arguments) {
        boolean opens = opensToSend(tool, arguments);
        if (!sends(tool) && !opens) return "";
        try {
            JsonValue bare = without(arguments, "send", "timeoutSeconds");
            Target t = switch (tool) {
                case "send_http1_request", "create_repeater_tab" -> http1Target(bare);
                case "create_repeater" -> historyTarget(integer(arguments, "id", -1));
                default -> http2Target(bare);
            };
            if (t == null) throw new Refused("No HTTP request found for this history ID.");
            return (opens ? "The new tab is sent at once:\n" : "") + describe(t.service(), t.request());
        } catch (Refused e) {
            throw e;
        } catch (RuntimeException e) {
            return "";   // the call itself will be refused as invalid
        }
    }

    /** Whether this call opens a Repeater tab and presses its Send. */
    private static boolean opensToSend(String tool, JsonValue arguments) {
        return tool.startsWith("create_repeater") && Boolean.TRUE.equals(flag(arguments, "send"));
    }

    static String describe(opensuite.core.HttpService service, opensuite.core.HttpMessage request) {
        String text = new String(request.raw(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        boolean nowhere = service.host().isEmpty();   // a tab whose target is not filled in yet
        StringBuilder out = new StringBuilder(nowhere ? "No target yet" : service.url()).append('\n');
        if (text.length() > MOST_SHOWN) out.append(text, 0, MOST_SHOWN).append("\n[").append(text.length() - MOST_SHOWN).append(" more characters not shown]");
        else out.append(text);
        String host = request.header("Host");
        if (!nowhere && host != null && !host.strip().equalsIgnoreCase(service.host()) && !host.strip().equalsIgnoreCase(service.host() + ":" + service.port()))
            out.append("\n\nNote: the Host header says ").append(host.strip()).append(", but the request goes to ").append(service.host()).append(':').append(service.port());
        return out.toString();
    }

    private String createRepeaterHttp2Tab(JsonValue arguments) {
        return openInRepeater(http2Target(without(arguments, "send", "timeoutSeconds")), opensuite.core.HttpMode.HTTP_2, arguments, null);
    }

    /** The most of a response body returned to the agent; the history keeps what was received. */
    private static final int MAX_REPLY_BODY = 1 << 20;

    /** Send the request now, in the mode asked, and answer with what came back. The exchange is kept in the history. */
    private String sendRequest(Target t, opensuite.core.HttpMode mode) {
        var got = exchange(t, mode, null);
        var reply = shortened(got.response());
        return toolResult("{\"historyId\":" + got.entry().number() + ",\"status\":" + got.response().statusCode()
                + ",\"bodyTruncated\":" + (reply != got.response()) + ",\"response\":" + McpContent.message(reply) + "}");
    }

    /** A history entry and the response it was made with, whole: a project may keep less of a long one than came. */
    private record Exchange(opensuite.core.LogEntry entry, opensuite.core.HttpMessage response) {}

    /** One request sent as it is written, and kept in the history, noted with what is given. */
    private Exchange exchange(Target t, opensuite.core.HttpMode mode, String notes) {
        var options = new opensuite.core.HttpClient.Options();
        options.mode = mode;
        options.followRedirects = false;
        options.unpackGzip = true;
        // The person's stored logins for a host are theirs, not the agent's to spend.
        options.platformAuth = false;
        var result = new opensuite.core.HttpClient().send(t.service(), t.request(), options);
        if (!result.ok()) throw new Refused("The request failed: " + (result.error.isEmpty() ? "no response" : result.error.replaceAll("\\p{Cntrl}", " ")));
        var entry = new opensuite.core.LogEntry("mcp", t.service(), t.request());
        entry.setResponse(result.response);
        entry.setRemoteIp(result.remoteIp);
        entry.setDurationMillis(result.millis);
        entry.setNotes(notes);
        context.store().add(entry);
        context.siteMapChanged(entry);
        return new Exchange(entry, result.response);
    }

    private Target http2Target(JsonValue arguments) {
        Set<String> required = Set.of("pseudoHeaders", "headers", "requestBody", "targetHostname", "targetPort", "usesHttps");
        Set<String> allowed = Set.of("pseudoHeaders", "headers", "requestBody", "targetHostname", "targetPort", "usesHttps", "tabName");
        if (arguments == null || !arguments.keys().containsAll(required)
                || arguments.keys().stream().anyMatch(key -> !allowed.contains(key))) throw new IllegalArgumentException();
        String host = string(arguments.get("targetHostname"));
        String body = string(arguments.get("requestBody"));
        JsonValue portValue = arguments.get("targetPort"), secureValue = arguments.get("usesHttps");
        JsonValue nameValue = arguments.get("tabName");
        if (host == null || body == null || !portValue.isNumber() || !secureValue.isBoolean()
                || (nameValue != null && !nameValue.isString())) throw new IllegalArgumentException();
        int port = Integer.parseInt(portValue.raw());
        boolean secure = secureValue.asBoolean();
        String caption = nameValue == null ? null : nameValue.asString();
        if (host.isBlank() || port < 1 || port > 65535 || host.contains("/") || host.contains("\\")
                || host.chars().anyMatch(Character::isWhitespace)) throw new IllegalArgumentException();

        var pseudo = stringMap(arguments.get("pseudoHeaders"));
        var headers = stringMap(arguments.get("headers"));
        String method = takePseudo(pseudo, "method");
        String path = takePseudo(pseudo, "path");
        String scheme = takePseudo(pseudo, "scheme");
        String authority = takePseudo(pseudo, "authority");
        if (!pseudo.isEmpty() || method == null || method.isBlank() || path == null || path.isBlank()
                || method.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))
                || !(path.startsWith("/") || path.equals("*")) || path.chars().anyMatch(Character::isISOControl)
                || (scheme != null && !scheme.equalsIgnoreCase(secure ? "https" : "http"))) throw new IllegalArgumentException();
        var service = new opensuite.core.HttpService(host, port, secure);
        String targetAuthority = host + (service.defaultPort() ? "" : ":" + port);
        if (authority != null && !authority.equalsIgnoreCase(targetAuthority)) {
            throw new IllegalArgumentException("HTTP/2 :authority must match targetHostname and targetPort.");
        }
        StringBuilder raw = new StringBuilder(method).append(' ').append(path).append(" HTTP/1.1\r\nHost: ")
                .append(targetAuthority).append("\r\n");
        for (var header : headers.entrySet()) {
            String key = header.getKey(), value = header.getValue();
            if (key.isBlank() || key.chars().anyMatch(c -> Character.isWhitespace(c) || c == ':' || Character.isISOControl(c))
                    || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) throw new IllegalArgumentException();
            if (key.equalsIgnoreCase("host")) {
                if (!value.equalsIgnoreCase(targetAuthority)) throw new IllegalArgumentException();
                continue;
            }
            raw.append(key).append(": ").append(value).append("\r\n");
        }
        raw.append("\r\n").append(body);
        return new Target(service, new opensuite.core.HttpMessage(withLogins(raw.toString(), service).getBytes(StandardCharsets.UTF_8)), caption);
    }

    private static java.util.LinkedHashMap<String, String> stringMap(JsonValue value) {
        if (value == null || !value.isObject()) throw new IllegalArgumentException();
        var out = new java.util.LinkedHashMap<String, String>();
        for (String key : value.keys()) {
            String item = string(value.get(key));
            if (item == null) throw new IllegalArgumentException();
            out.put(key, item);
        }
        return out;
    }

    private static String takePseudo(java.util.Map<String, String> pseudo, String name) {
        String shortName = pseudo.remove(name);
        String fullName = pseudo.remove(":" + name);
        if (shortName != null && fullName != null) throw new IllegalArgumentException();
        return fullName != null ? fullName : shortName;
    }

    // ---- marks, and two answers compared ----

    /** A changing call worked out before the person is asked: what they are shown, and what is then done, which is that and nothing else. */
    private record Step(String about, java.util.function.Supplier<String> run) {}

    private Step step(String tool, JsonValue arguments) {
        return switch (tool) {
            case "mark_traffic" -> mark(arguments);
            case "save_account" -> saveAccount(arguments);
            case "send_as_accounts" -> sendAs(arguments);
            default -> null;
        };
    }

    private String compareResponses(JsonValue arguments) {
        only(arguments, "first", "second", "maxChanges");
        int first = integer(arguments, "first", -1), second = integer(arguments, "second", -1), most = integer(arguments, "maxChanges", 30);
        if (first < 1 || second < 1 || most < 1 || most > 200) throw new IllegalArgumentException();
        var a = entry(first);
        var b = entry(second);
        if (a == null || b == null) return toolError("No HTTP history entry found for ID " + (a == null ? first : second) + ".");
        var one = a.response();
        var two = b.response();
        if (one == null || two == null) return toolError("History entry " + (one == null ? first : second) + " has no response.");
        boolean partial = a.bodyDropped() || a.bodyTruncated() || b.bodyDropped() || b.bodyTruncated();
        return toolResult("{\"first\":" + size(first, one) + ",\"second\":" + size(second, two) + "," + McpChanges.of(one, two, this::withoutLogins).fields(most)
                + (partial ? ",\"note\":\"The project did not keep the whole body of one of them.\"" : "") + "}");
    }

    private static String size(int id, opensuite.core.HttpMessage response) {
        return "{\"historyId\":" + id + ",\"status\":" + response.statusCode() + ",\"bodyBytes\":" + McpContent.bytes(response).length + "}";
    }

    private Step mark(JsonValue arguments) {
        only(arguments, "id", "notes", "highlight", "organizer");
        int id = integer(arguments, "id", -1);
        String notes = optionalText(arguments, "notes"), highlight = optionalText(arguments, "highlight");
        boolean organizer = Boolean.TRUE.equals(flag(arguments, "organizer"));
        if (id < 1 || notes != null && (notes.isBlank() || notes.length() > 4000) || notes == null && highlight == null && !organizer
                || highlight != null && java.util.Arrays.stream(opensuite.ui.Theme.HIGHLIGHTS).noneMatch(c -> c[1].equals(highlight))) throw new IllegalArgumentException();
        var entry = entry(id);
        if (entry == null) throw new Refused("No HTTP history entry found for ID " + id + ".");
        String about = "History entry " + id + ", " + entry.method() + " " + entry.url() + (highlight == null ? "" : "\nColour: " + highlight)
                + (organizer ? "\nSaved to Organizer" : "") + (notes == null ? "" : "\nNotes: " + notes);
        return new Step(about, () -> {
            if (notes != null) entry.setNotes(entry.notes().isBlank() ? notes : entry.notes() + "\n" + notes);
            if (highlight != null) entry.setHighlight(highlight.equals("none") ? "" : highlight);
            context.store().updated(entry);
            if (organizer) {
                var request = entry.request();
                var response = entry.response();
                var item = new opensuite.organizer.OrganizerItem(entry.service(), request == null ? null : request.copy(), response == null ? null : response.copy(),
                        "History #" + id, entry.tool(), entry.durationMillis());
                item.notes = entry.notes();
                context.organizer().add(item);
                context.touch();
            }
            return toolResult("{\"id\":" + id + ",\"notes\":" + Json.quote(entry.notes()) + ",\"highlight\":" + Json.quote(entry.highlight()) + ",\"savedToOrganizer\":" + organizer + "}");
        });
    }

    // ---- test accounts ----

    private String listAccounts(JsonValue arguments) {
        requireEmpty(arguments);
        var byName = new java.util.LinkedHashMap<String, java.util.StringJoiner>();
        for (var l : context.sessions().logins())
            byName.computeIfAbsent(l.account(), k -> new java.util.StringJoiner(",")).add("{\"site\":" + Json.quote(l.site()) + ",\"headers\":["
                    + String.join(",", l.headers().keySet().stream().map(Json::quote).toList()) + "],\"saved\":" + l.saved() + "}");
        return toolResult("{\"accounts\":[" + String.join(",", byName.entrySet().stream()
                .map(e -> "{\"name\":" + Json.quote(e.getKey()) + ",\"sites\":[" + e.getValue() + "]}").toList()) + "]}");
    }

    private Step saveAccount(JsonValue arguments) {
        only(arguments, "name", "historyId", "headers");
        String name = optionalText(arguments, "name");
        int id = integer(arguments, "historyId", -1);
        if (name == null || id < 1) throw new IllegalArgumentException();
        Target t = historyTarget(id);
        if (t == null) throw new Refused("No HTTP request found for this history ID.");
        AccountLogin login;
        try {
            login = AccountLogin.of(name, t.service(), t.request(), arguments.get("headers") == null ? null : texts(arguments.get("headers")));
        } catch (IllegalArgumentException e) {
            throw new Refused(e.getMessage());
        }
        boolean replaces = context.sessions().logins().stream().anyMatch(l -> l.account().equals(login.account()) && l.site().equals(login.site()));
        return new Step("The login of history entry " + id + " is saved as account " + Json.quote(login.account()) + " at " + login.site() + ": "
                + String.join(", ", login.headers().keySet()) + (replaces ? "\nIt replaces the one saved for that account there." : ""), () -> {
            context.sessions().saveLogin(login);
            return toolResult("{\"name\":" + Json.quote(login.account()) + ",\"site\":" + Json.quote(login.site()) + ",\"headers\":["
                    + String.join(",", login.headers().keySet().stream().map(Json::quote).toList()) + "],\"replaced\":" + replaces + "}");
        });
    }

    /** One send of a request: as whom, and the request with that login in it. */
    private record Turn(String as, opensuite.core.HttpMessage request) {}

    private Step sendAs(JsonValue arguments) {
        only(arguments, "accounts", "loggedOut", "historyId", "tabId", "content", "targetHostname", "targetPort", "usesHttps", "maxChanges");
        int most = integer(arguments, "maxChanges", 10);
        List<String> names = texts(arguments.get("accounts"));
        if (names.isEmpty() || names.size() > 10 || most < 1 || most > 200 || Set.copyOf(names).size() != names.size()) throw new IllegalArgumentException();
        boolean given = arguments.get("content") != null;
        if ((given ? 1 : 0) + (arguments.get("historyId") != null ? 1 : 0) + (arguments.get("tabId") != null ? 1 : 0) != 1
                || !given && (arguments.get("targetHostname") != null || arguments.get("targetPort") != null || arguments.get("usesHttps") != null))
            throw new Refused("Give the request one way: historyId, tabId, or content with targetHostname, targetPort and usesHttps.");
        Target t;
        var mode = opensuite.core.HttpMode.HTTP_1;
        if (given) {
            t = http1Target(without(arguments, "accounts", "loggedOut", "maxChanges"));
        } else if (arguments.get("tabId") != null) {
            var tab = requestTab(integer(arguments, "tabId", -1));
            t = new Target(tab.service(), tab.request(), tab.title());
            mode = tab.mode();
        } else {
            t = historyTarget(integer(arguments, "historyId", -1));
            if (t == null) throw new Refused("No HTTP request found for this history ID.");
            if (t.request().startLine().endsWith("HTTP/2")) mode = opensuite.core.HttpMode.HTTP_2;
            // What the browser had in its cache was one account's: with these, the others are answered "not modified".
            var fresh = t.request().copy();
            for (String h : List.of("If-None-Match", "If-Modified-Since")) if (fresh.header(h) != null) fresh.removeHeader(h);
            t = new Target(t.service(), fresh, t.caption());
        }
        var taken = AccountLogin.headersAt(t.service(), context.sessions().logins());
        List<Turn> turns = new java.util.ArrayList<>();
        List<String> told = new java.util.ArrayList<>();
        for (String name : names) {
            var login = context.sessions().login(name, t.service());
            if (login == null) throw new Refused("No login is saved for account " + name + " at " + t.service().url() + ". list_accounts shows what there is; save_account saves one from a request sent as that account.");
            turns.add(new Turn(name, AccountLogin.as(login, t.request(), taken)));
            told.add(name + " (" + String.join(", ", login.headers().keySet()) + ")");
        }
        if (!Boolean.FALSE.equals(flag(arguments, "loggedOut"))) {
            turns.add(new Turn(null, AccountLogin.as(null, t.request(), taken)));
            told.add("logged out");
        }
        var bare = AccountLogin.as(null, t.request(), taken);
        var protocol = mode;
        var service = t.service();
        var left = loginLike(bare);
        return new Step("Sent " + (turns.size() == 1 ? "once" : turns.size() + " times") + ", as: " + String.join(", ", told) + "\n" + describe(t.service(), bare),
                () -> sendTurns(service, turns, protocol, taken, left, most));
    }

    /** Headers that by their name may also say who is asking, though no saved login has them. */
    private static List<String> loginLike(opensuite.core.HttpMessage request) {
        return request.headerLines().stream().filter(l -> l.indexOf(':') > 0).map(l -> l.substring(0, l.indexOf(':')).strip())
                .filter(n -> n.matches("(?i).*(auth|token|session|jwt|csrf|xsrf|api-?key|secret|user-?id).*")).distinct().toList();
    }

    private String sendTurns(opensuite.core.HttpService service, List<Turn> turns, opensuite.core.HttpMode mode, Set<String> taken, List<String> left, int most) {
        opensuite.core.HttpMessage first = null;
        String firstAs = null;
        var results = new java.util.StringJoiner(",");
        for (Turn turn : turns) {
            String as = "\"account\":" + (turn.as() == null ? "null" : Json.quote(turn.as())) + ",\"loggedOut\":" + (turn.as() == null);
            Exchange got;
            try {
                got = exchange(new Target(service, turn.request(), null), mode, turn.as() == null ? "Sent logged out" : "Sent as " + turn.as());
            } catch (Refused e) {
                results.add("{" + as + ",\"error\":" + Json.quote(e.getMessage()) + "}");   // the others are still sent
                continue;
            }
            var reply = got.response();
            String location = reply.header("Location");
            results.add("{" + as + ",\"historyId\":" + got.entry().number() + ",\"status\":" + reply.statusCode() + ",\"bodyBytes\":" + McpContent.bytes(reply).length
                    + ",\"millis\":" + got.entry().durationMillis() + (location == null ? "" : ",\"location\":" + Json.quote(location))
                    + (first == null ? "" : ",\"comparedWith\":" + firstAs + ",\"comparison\":{" + McpChanges.of(first, reply, this::withoutLogins).fields(most) + "}") + "}");
            if (first == null) {
                first = reply;
                firstAs = turn.as() == null ? "\"logged out\"" : Json.quote(turn.as());
            }
        }
        return toolResult("{\"target\":" + Json.quote(service.url()) + ",\"loginHeaders\":[" + String.join(",", taken.stream().map(Json::quote).toList())
                + "]" + (left.isEmpty() ? "" : ",\"stillInRequest\":[" + String.join(",", left.stream().map(Json::quote).toList())
                        + "],\"warning\":\"These headers went with every send and may be a login too. If so, save the account again and name them in headers.\"")
                + ",\"results\":[" + results + "]}");
    }

    private static List<String> texts(JsonValue list) {
        if (list == null || !list.isArray() || list.asArray().stream().anyMatch(v -> !v.isString() || v.asString().isBlank())) throw new IllegalArgumentException();
        return list.asArray().stream().map(v -> v.asString().strip()).toList();
    }

    /** What an agent is answered, with the accounts' login values out of it: it works with the accounts, and has no need of what logs them in. */
    private String withoutLogins(String answer) {
        List<AccountLogin.Secret> secrets = new java.util.ArrayList<>();
        for (var l : context.sessions().logins()) secrets.addAll(l.secrets());
        secrets.sort(java.util.Comparator.comparingInt((AccountLogin.Secret x) -> x.value().length()).reversed());   // one may be part of another
        String out = answer;
        for (var secret : secrets) {
            // As it stands in JSON, and in JSON that is itself a text in JSON.
            String once = inJson(secret.value()), label = inJson(secret.label());
            out = out.replace(inJson(once), inJson(label)).replace(once, label);
        }
        return out;
    }

    private static String inJson(String text) {
        String quoted = Json.quote(text);
        return quoted.substring(1, quoted.length() - 1);
    }

    private static final java.util.regex.Pattern LOGIN_WORDS = java.util.regex.Pattern.compile("\\[login of ([^\\]:]{1,40}): [^\\]\r\n]{1,200}]");

    /** An agent's request with the values back where {@link #withoutLogins} put words for them; refused for any site that is not the account's. */
    private String withLogins(String content, opensuite.core.HttpService service) {
        var found = LOGIN_WORDS.matcher(content);
        var out = new StringBuilder();
        while (found.find()) {
            String words = found.group(), account = found.group(1);
            if (context.sessions().logins().stream().noneMatch(l -> l.account().equals(account))) continue;   // no words of ours
            var login = service == null ? null : context.sessions().login(account, service);
            String value = login == null ? null : login.secrets().stream().filter(x -> x.label().equals(words)).map(AccountLogin.Secret::value).findFirst().orElse(null);
            if (value == null) throw new Refused("The request holds " + words + ", and that account has no such login saved for " + (service == null ? "this" : service.url()) + ".");
            found.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(value));
        }
        return found.appendTail(out).toString();
    }

    /** The request text of a call on a tab, with the login values it stands for. */
    private String content(JsonValue arguments, opensuite.core.HttpService service) {
        String text = optionalText(arguments, "content");
        return text == null ? null : withLogins(text, service);
    }

    /** Refuse to point a request that carries a saved login at a site that login is not for. */
    private void stays(opensuite.core.HttpMessage request, opensuite.core.HttpService service) {
        String raw = opensuite.core.Bytes.str(request.raw());
        var logins = context.sessions().logins();
        for (var l : logins) for (var secret : l.secrets())
            if (raw.contains(secret.value()) && logins.stream().noneMatch(o -> o.covers(service) && o.secrets().stream().anyMatch(x -> x.value().equals(secret.value()))))
                throw new Refused("The request in that tab carries the login of account " + l.account() + ", which is not saved for " + service.url() + ". Give the request without it as content.");
    }

    // ---- Repeater's tabs ----

    /** Why a step on a tab could not be made, in words for the agent. */
    private static final class Refused extends RuntimeException {
        Refused(String why) { super(why); }
    }

    /** How long a step on the event thread may take before the agent is told that Open Suite is busy. */
    private static final int STEP_SECONDS = 5;

    private opensuite.core.RepeaterControl repeater() {
        var control = context.repeaterControl();
        if (control == null) throw new Refused("The Repeater tool is not available in this session.");
        return control;
    }

    /** A step on Repeater's tabs, made on the event thread. */
    private <T> T inRepeater(java.util.function.Function<opensuite.core.RepeaterControl, T> step) {
        var control = repeater();
        var task = new java.util.concurrent.FutureTask<>(() -> step.apply(control));
        javax.swing.SwingUtilities.invokeLater(task);
        try {
            return task.get(STEP_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused("Interrupted.");
        } catch (java.util.concurrent.TimeoutException e) {
            task.cancel(false);   // a step that has not begun is not made later, after the agent was told it was not
            throw new Refused("Open Suite was too busy to answer. Try again.");
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof Refused r) throw r;
            throw new Refused("Open Suite could not do that: " + e.getCause());
        }
    }

    private void openRepeater() {
        if (context.frame() instanceof opensuite.ui.SuiteFrame f) f.selectTool("repeater");
    }

    private static opensuite.core.RepeaterControl.TabInfo tab(opensuite.core.RepeaterControl control, int id) {
        return control.tabs().stream().filter(t -> t.id() == id).findFirst()
                .orElseThrow(() -> new Refused("No Repeater tab has the number " + id + ". repeater_list_tabs lists them."));
    }

    private opensuite.core.RepeaterControl.TabInfo tab(int id) { return inRepeater(c -> tab(c, id)); }

    private opensuite.core.RepeaterControl.TabInfo requestTab(int id) {
        var t = tab(id);
        if (t.webSocket()) throw new Refused("That is a WebSocket tab. Only a request tab can be read, changed or sent here.");
        return t;
    }

    /** The tab a changing call works on, as it stands before the person is asked; null for a call that works on none. */
    private opensuite.core.RepeaterControl.TabInfo askedTab(String tool, JsonValue arguments) {
        return switch (tool) {
            case "repeater_send", "repeater_edit_tab" -> {
                int id = integer(arguments, "tabId", -1);
                if (id < 1) throw new IllegalArgumentException();
                yield requestTab(id);
            }
            case "repeater_select_tab", "repeater_close_tab", "repeater_cancel" -> tab(requiredInteger(arguments, "tabId", 1));
            default -> null;
        };
    }

    /** What a call does to a tab, for the person asked: which tab it is, and for a send or a change the request it will then hold. */
    private String aboutTab(String tool, JsonValue arguments, opensuite.core.RepeaterControl.TabInfo tab) {
        String which = "Repeater tab " + tab.id() + ", " + Json.quote(tab.title());
        boolean send = tool.equals("repeater_send");
        if (!send && !tool.equals("repeater_edit_tab")) return which;
        Change change = send ? sendChange(arguments, tab) : editChange(arguments, tab);
        return which + (send ? ", is sent:\n" : ", is changed and not sent. It will hold:\n")
                + (change.title() == null ? "" : "Name: " + Json.quote(change.title()) + "\n")
                + (change.mode() == null ? "" : "Protocol: " + change.mode() + "\n")
                + describe(change.service() == null ? tab.service() : change.service(), change.content() == null ? tab.request()
                        : new opensuite.core.HttpMessage(change.content().getBytes(StandardCharsets.UTF_8)));
    }

    /** What a call puts in a tab; null where the tab keeps what it has. */
    private record Change(opensuite.core.HttpService service, String content, opensuite.core.HttpMode mode, String title) {}

    private Change sendChange(JsonValue arguments, opensuite.core.RepeaterControl.TabInfo tab) {
        only(arguments, "tabId", "content", "timeoutSeconds");
        timeout(arguments);
        return new Change(null, content(arguments, tab.service()), null, null);
    }

    private Change editChange(JsonValue arguments, opensuite.core.RepeaterControl.TabInfo tab) {
        only(arguments, "tabId", "content", "targetHostname", "targetPort", "usesHttps", "mode", "tabName");
        if (arguments.keys().size() < 2) throw new IllegalArgumentException();
        String host = optionalText(arguments, "targetHostname"), mode = optionalText(arguments, "mode"), title = optionalText(arguments, "tabName");
        int port = integer(arguments, "targetPort", 0);
        Boolean secure = flag(arguments, "usesHttps");
        if (arguments.get("targetPort") != null && (port < 1 || port > 65535) || title != null && title.isBlank()) throw new IllegalArgumentException();
        if (host != null && (host.isBlank() || host.contains("/") || host.contains("\\") || host.chars().anyMatch(Character::isWhitespace)))
            throw new IllegalArgumentException();
        opensuite.core.HttpService service = null;
        if (host != null || port > 0 || secure != null) {
            var now = tab.service();
            boolean tls = secure != null ? secure : now.secure();
            // A change of scheme alone moves a default port with it.
            int to = port > 0 ? port : now.defaultPort() && tls != now.secure() ? (tls ? 443 : 80) : now.port();
            service = new opensuite.core.HttpService(host != null ? host : now.host(), to, tls);
        }
        String content = content(arguments, service != null ? service : tab.service());
        if (service != null && content == null) stays(tab.request(), service);
        return new Change(service, content, mode == null ? null : opensuite.core.HttpMode.valueOf(mode), title);
    }

    /**
     * Put a change in a tab, on the event thread and in one step with what is done next, and only while the tab still is as the person
     * was shown it: another call, allowed in between, may have put something else there.
     */
    private static void change(opensuite.core.RepeaterControl control, opensuite.core.RepeaterControl.TabInfo shown, Change change) {
        var now = tab(control, shown.id());
        if (now.sending()) throw new Refused("That tab is still sending. Wait for it, or use repeater_cancel.");
        if (!now.service().equals(shown.service()) || now.mode() != shown.mode() || !java.util.Arrays.equals(now.request().raw(), shown.request().raw()))
            throw new Refused("The tab was changed while this call waited for an answer, so nothing was done. Read it with repeater_get_tab and ask again.");
        control.edit(shown.id(), change.service(), change.content(), change.mode(), change.title());
    }

    private static String tabRow(opensuite.core.RepeaterControl.TabInfo t) {
        String row = "\"tabId\":" + t.id() + ",\"title\":" + Json.quote(t.title()) + ",\"group\":" + (t.group() == null ? "null" : Json.quote(t.group()))
                + ",\"selected\":" + t.selected() + ",\"status\":" + Json.quote(t.status());
        if (t.webSocket()) return row + ",\"kind\":\"websocket\"";
        return row + ",\"kind\":\"http\",\"target\":" + Json.quote(t.service().host().isEmpty() ? "" : t.service().url()) + ",\"mode\":\"" + t.mode().name()
                + "\",\"requestLine\":" + Json.quote(t.request().startLine()) + ",\"sending\":" + t.sending() + ",\"sends\":" + t.sends();
    }

    private String repeaterTabs(JsonValue arguments) {
        requireEmpty(arguments);
        return toolResult("{\"tabs\":[" + String.join(",", inRepeater(opensuite.core.RepeaterControl::tabs).stream()
                .map(t -> "{" + tabRow(t) + "}").toList()) + "]}");
    }

    private String repeaterTab(JsonValue arguments) {
        var t = requestTab(requiredInteger(arguments, "tabId", 1));
        boolean answered = t.response() != null && t.response().raw().length > 0;
        var reply = answered ? shortened(t.response()) : null;
        return toolResult("{" + tabRow(t) + ",\"request\":" + McpContent.message(t.request()) + ",\"response\":" + McpContent.message(reply)
                + ",\"bodyTruncated\":" + (reply != t.response() && answered) + "}");
    }

    private String repeaterStep(JsonValue arguments, java.util.function.BiFunction<opensuite.core.RepeaterControl, Integer, Boolean> step, String done) {
        int id = requiredInteger(arguments, "tabId", 1);
        if (!inRepeater(c -> step.apply(c, tab(c, id).id()))) return toolError(switch (done) {
            case "closed" -> "The last tab cannot be closed.";
            case "cancelled" -> "Nothing is being sent in that tab.";
            default -> "That tab could not be " + done + ".";
        });
        return toolResult("{\"tabId\":" + id + ",\"status\":\"" + done + "\"}");
    }

    private String repeaterEdit(JsonValue arguments, opensuite.core.RepeaterControl.TabInfo shown) {
        Change change = editChange(arguments, shown);
        return toolResult("{" + tabRow(inRepeater(c -> { change(c, shown, change); return tab(c, shown.id()); })) + "}");
    }

    private String repeaterSend(JsonValue arguments, opensuite.core.RepeaterControl.TabInfo shown) {
        Change change = sendChange(arguments, shown);
        return answer(shown.id(), timeout(arguments), null, inRepeater(c -> { change(c, shown, change); return c.send(shown.id()); }));
    }

    /** Open a request in Repeater and, when asked, send it there. Without Repeater's own control it is handed over as "Send to Repeater" does. */
    private String openInRepeater(Target t, opensuite.core.HttpMode mode, JsonValue arguments, String more) {
        boolean send = Boolean.TRUE.equals(flag(arguments, "send"));
        int seconds = timeout(arguments);
        String extra = (more == null ? "" : more + ",") + "\"target\":" + Json.quote(t.service().url()) + (mode == null ? "" : ",\"mode\":\"HTTP/2\"");
        if (context.repeaterControl() == null) {
            if (send) return toolError("The Repeater tool is not available in this session.");
            if (mode == null) context.sendTo("repeater", t.service(), t.request(), null, t.caption());
            else context.sendTo("repeater", t.service(), t.request(), null, t.caption(), mode);
            return toolResult("{\"status\":\"queued\"," + extra + "}");
        }
        int id = inRepeater(c -> c.open(t.service(), t.request(), t.caption(), mode));
        context.arrived("repeater");
        return send ? answer(id, seconds, extra, inRepeater(c -> c.send(id))) : toolResult("{\"status\":\"opened\",\"tabId\":" + id + "," + extra + "}");
    }

    /** Wait for what comes back to a tab whose Send was pressed; {@code sent} is null when it was still sending. */
    private static String answer(int id, int seconds, String more, java.util.concurrent.CompletableFuture<opensuite.core.RepeaterControl.Sent> sent) {
        String head = "{\"tabId\":" + id + "," + (more == null ? "" : more + ",");
        if (sent == null) return toolError("That tab is still sending. Wait for it, or use repeater_cancel.");
        opensuite.core.RepeaterControl.Sent done;
        try {
            done = sent.get(seconds, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return toolError("Interrupted while waiting for the response.");
        } catch (java.util.concurrent.TimeoutException e) {
            return toolResult(head + "\"status\":\"sending\",\"note\":\"No response after " + seconds
                    + " seconds; the tab is still waiting. repeater_get_tab reads it later, repeater_cancel stops it.\"}");
        } catch (java.util.concurrent.ExecutionException e) {
            return toolError("The request failed: " + e.getCause());
        }
        if (!done.answered()) return toolError("The request in tab " + id + " got no response: " + done.status());
        var reply = shortened(done.response());
        return toolResult(head + "\"status\":" + done.response().statusCode() + ",\"historyId\":" + done.historyId() + ",\"millis\":" + done.millis()
                + ",\"tabStatus\":" + Json.quote(done.status()) + ",\"bodyTruncated\":" + (reply != done.response()) + ",\"response\":" + McpContent.message(reply) + "}");
    }

    private static int timeout(JsonValue arguments) {
        int seconds = integer(arguments, "timeoutSeconds", 60);
        if (seconds < 1 || seconds > 600) throw new IllegalArgumentException();
        return seconds;
    }

    /** The message itself, or a copy with its body cut at what is returned to an agent. */
    private static opensuite.core.HttpMessage shortened(opensuite.core.HttpMessage message) {
        if (message.body().length <= MAX_REPLY_BODY) return message;
        return new opensuite.core.HttpMessage(java.util.Arrays.copyOf(message.raw(), message.bodyOffset() + MAX_REPLY_BODY));
    }

    // ---- the window ----

    /** How long a page just brought to the front is given to lay itself out, since long messages are laid out away from the event thread. */
    private static final int SETTLE_MS = 350;

    private String screenshot(JsonValue arguments) {
        JsonValue given = arguments == null ? JsonValue.parse("{}") : arguments;
        only(given, "tool", "repeaterTabId", "window", "id", "scale", "saveTo", "includeImage");
        String tool = optionalText(given, "tool"), saveTo = optionalText(given, "saveTo");
        Integer tabId = optionalInteger(given, "repeaterTabId");
        JsonValue scaleValue = given.get("scale");
        double scale = scaleValue == null ? 1 : scaleValue.isNumber() ? Double.parseDouble(scaleValue.raw()) : -1;
        if (!(scale >= 0.25 && scale <= 3) || tool != null && tabId != null && !tool.equalsIgnoreCase("repeater")) throw new IllegalArgumentException();
        boolean include = !Boolean.FALSE.equals(flag(given, "includeImage"));
        java.nio.file.Path file = saveTo == null ? null : pictureFile(saveTo);
        if (tool != null) ui.openTool(tool);
        if (tabId != null) {
            ui.openTool("repeater");
            tab(tabId);
            inRepeater(c -> c.select(tabId));
        }
        if (tool != null || tabId != null) {
            try { Thread.sleep(SETTLE_MS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        var picture = ui.picture(optionalInteger(given, "window"), optionalInteger(given, "id"), scale);
        byte[] png;
        try {
            var out = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(picture.image(), "png", out);
            png = out.toByteArray();
            if (file != null) {
                java.nio.file.Files.createDirectories(file.getParent());
                java.nio.file.Files.write(file, png, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
            }
        } catch (java.nio.file.FileAlreadyExistsException e) {
            return toolError("There is already a file at " + file + ". Give another name.");
        } catch (IOException e) {
            return toolError("The picture could not be written: " + e.getMessage());
        }
        String about = "{\"window\":" + Json.quote(picture.window()) + ",\"width\":" + picture.width() + ",\"height\":" + picture.height()
                + ",\"scale\":" + scale + (file == null ? "" : ",\"savedTo\":" + Json.quote(file.toString())) + "}";
        // No structuredContent here: a client that prefers it would drop the picture.
        return "{\"content\":[" + (include ? "{\"type\":\"image\",\"mimeType\":\"image/png\",\"data\":\""
                + Base64.getEncoder().encodeToString(png) + "\"}," : "") + "{\"type\":\"text\",\"text\":" + Json.quote(about) + "}]}";
    }

    private static java.nio.file.Path pictureFile(String name) {
        java.nio.file.Path file;
        try { file = java.nio.file.Path.of(name).normalize(); }
        catch (java.nio.file.InvalidPathException e) { throw new IllegalArgumentException(); }
        if (!file.isAbsolute() || !name.toLowerCase(java.util.Locale.ROOT).endsWith(".png"))
            throw new UiControl.Refused("saveTo takes an absolute path that ends in .png.");
        if (java.nio.file.Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new UiControl.Refused("There is already a file at " + file + ". Give another name.");
        return file;
    }

    private String openTool(JsonValue arguments) {
        only(arguments, "name");
        String name = optionalText(arguments, "name");
        if (name == null) throw new IllegalArgumentException();
        ui.openTool(name);
        return toolResult("{\"tool\":" + Json.quote(name.toLowerCase(java.util.Locale.ROOT)) + "}");
    }

    private String uiSnapshot(JsonValue arguments) {
        if (arguments != null) only(arguments, "window", "labels");
        return toolResult(ui.snapshot(optionalInteger(arguments, "window"), Boolean.TRUE.equals(flag(arguments, "labels"))));
    }

    private String uiClick(JsonValue arguments) {
        only(arguments, "id", "window", "x", "y", "button", "clicks", "modifiers");
        String button = optionalText(arguments, "button");
        int clicks = integer(arguments, "clicks", 1), mask = 0;
        if (button == null) button = "left";
        if (!Set.of("left", "right", "middle").contains(button) || clicks < 1 || clicks > 3) throw new IllegalArgumentException();
        JsonValue modifiers = arguments.get("modifiers");
        if (modifiers != null && !modifiers.isArray()) throw new IllegalArgumentException();
        if (modifiers != null) for (JsonValue m : modifiers.asArray()) mask |= switch (String.valueOf(string(m))) {
            case "shift" -> java.awt.event.InputEvent.SHIFT_DOWN_MASK;
            case "ctrl" -> java.awt.event.InputEvent.CTRL_DOWN_MASK;
            case "alt" -> java.awt.event.InputEvent.ALT_DOWN_MASK;
            case "meta" -> java.awt.event.InputEvent.META_DOWN_MASK;
            default -> throw new IllegalArgumentException();
        };
        String what = ui.click(optionalInteger(arguments, "window"), optionalInteger(arguments, "id"), optionalInteger(arguments, "x"),
                optionalInteger(arguments, "y"), button, clicks, mask);
        return toolResult("{\"clicked\":" + Json.quote(what) + "}");
    }

    private String uiSet(JsonValue arguments) {
        only(arguments, "id", "text", "selected", "index");
        Integer id = optionalInteger(arguments, "id");
        if (id == null || arguments.keys().size() != 2) throw new IllegalArgumentException();
        ui.set(id, optionalText(arguments, "text"), flag(arguments, "selected"), optionalInteger(arguments, "index"));
        return toolResult("{\"set\":" + id + "}");
    }

    private String uiType(JsonValue arguments) {
        only(arguments, "id", "text");
        String text = optionalText(arguments, "text");
        if (text == null) throw new IllegalArgumentException();
        ui.type(optionalInteger(arguments, "id"), text);
        return toolResult("{\"typed\":" + text.length() + "}");
    }

    private String uiKey(JsonValue arguments) {
        only(arguments, "id", "key");
        String key = optionalText(arguments, "key");
        if (key == null || key.isBlank()) throw new IllegalArgumentException();
        ui.key(optionalInteger(arguments, "id"), key);
        return toolResult("{\"pressed\":" + Json.quote(key) + "}");
    }

    private String uiScroll(JsonValue arguments) {
        only(arguments, "id", "window", "x", "y", "notches");
        int notches = integer(arguments, "notches", 0);
        if (notches == 0 || Math.abs(notches) > 100) throw new IllegalArgumentException();
        ui.scroll(optionalInteger(arguments, "window"), optionalInteger(arguments, "id"), optionalInteger(arguments, "x"), optionalInteger(arguments, "y"), notches);
        return toolResult("{\"scrolled\":" + notches + "}");
    }

    private String uiMenu(JsonValue arguments) {
        only(arguments, "path");
        JsonValue path = arguments.get("path");
        if (path == null || !path.isArray() || path.asArray().isEmpty() || path.asArray().stream().anyMatch(p -> !p.isString())) throw new IllegalArgumentException();
        ui.menu(path.asArray().stream().map(JsonValue::asString).toList());
        return toolResult("{\"chosen\":" + path.raw() + "}");
    }

    // ---- arguments ----

    private static void only(JsonValue arguments, String... allowed) {
        if (arguments == null || !Set.of(allowed).containsAll(arguments.keys())) throw new IllegalArgumentException();
    }

    private static Boolean flag(JsonValue arguments, String field) { return arguments == null ? null : optionalBoolean(arguments, field); }

    private static Integer optionalInteger(JsonValue arguments, String field) {
        return arguments == null || arguments.get(field) == null ? null : Integer.valueOf(integer(arguments, field, 0));
    }

    private static String optionalText(JsonValue arguments, String field) {
        JsonValue value = arguments == null ? null : arguments.get(field);
        if (value == null) return null;
        if (!value.isString()) throw new IllegalArgumentException();
        return value.asString();
    }

    /** The arguments without these fields. */
    private static JsonValue without(JsonValue arguments, String... fields) {
        if (arguments == null) return null;
        var kept = new java.util.StringJoiner(",", "{", "}");
        for (String key : arguments.keys()) if (!Set.of(fields).contains(key)) kept.add(Json.quote(key) + ":" + arguments.get(key).raw());
        return JsonValue.parse(kept.toString());
    }

    private static String toolResult(String json) {
        return "{\"content\":[{\"type\":\"text\",\"text\":" + Json.quote(json) + "}],\"structuredContent\":" + json + "}";
    }

    private static String toolError(String message) {
        return "{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":" + Json.quote(message) + "}]}";
    }

    private static String error(String id, int code, String message) {
        return """
                {"jsonrpc":"2.0","id":%s,"error":{"code":%d,"message":"%s"}}
                """.formatted(id, code, message);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        if (body == null) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
