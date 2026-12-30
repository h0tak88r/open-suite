package opensuite.session;

import opensuite.core.HttpMessage;
import opensuite.core.HttpService;
import opensuite.core.LogEntry;
import opensuite.core.SessionHook;
import opensuite.core.SuiteContext;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Holds the cookie jar, the macros and the session-handling rules, and drives
 * them as the {@link SessionHook} the HttpClient consults around every send.
 *
 * <p>Any tool that passes this on its send options gets: cookies from the jar
 * applied to matching requests, Set-Cookie responses learned back into the jar,
 * and automatic re-authentication when a rule's trigger fires.
 */
public final class SessionManager implements SessionHook {

    private final SuiteContext ctx;
    private final CookieJar jar = new CookieJar();
    private final List<SessionRule> rules = new CopyOnWriteArrayList<>();
    private final List<Macro> macros = new CopyOnWriteArrayList<>();
    private final List<AccountLogin> logins = new CopyOnWriteArrayList<>();

    public SessionManager(SuiteContext ctx) {
        this.ctx = ctx;
        rules.add(defaultRule());
    }

    /** The rule a new project starts with: the scanner's requests carry the jar's cookies. */
    public static SessionRule defaultRule() {
        SessionRule r = new SessionRule();
        r.name = "Use cookies from the cookie jar";
        r.tools.add("scanner");
        r.trigger = SessionRule.Trigger.NONE;
        return r;
    }

    /** The tools whose traffic can update the cookie jar, and whether each does unless set otherwise. */
    public static final String[] JAR_TOOLS = { "proxy", "scanner", "repeater", "intruder", "sequencer", "extensions" };
    public static String jarKey(String tool) { return "sessions.jar." + tool; }

    /** Whether responses this tool receives update the cookie jar. */
    public boolean learnsFrom(String tool) {
        if (tool == null || ctx == null) return true;
        boolean known = false;
        for (String t : JAR_TOOLS) known |= t.equals(tool);
        if (!known) return true;   // discovery and the like have no tick box of their own
        return "true".equals(ctx.settings().get(jarKey(tool), "proxy".equals(tool) ? "true" : "false"));
    }

    // ---- tracer ----

    /** One thing the session handling did, for the sessions tracer. */
    public record Trace(long time, String tool, String url, String rule, String action) {}

    private static final int TRACE_CAP = 1000;
    private final java.util.ArrayDeque<Trace> trace = new java.util.ArrayDeque<>();
    private final List<Runnable> traceListeners = new CopyOnWriteArrayList<>();
    private volatile boolean tracing;

    /** Tracing costs a little on every request, so it only runs while a tracer window is open. */
    public void setTracing(boolean on) { tracing = on; }
    public boolean tracing() { return tracing; }
    public void addTraceListener(Runnable r) { traceListeners.add(r); }
    public void removeTraceListener(Runnable r) { traceListeners.remove(r); }
    public List<Trace> trace() { synchronized (trace) { return new ArrayList<>(trace); } }
    public void clearTrace() { synchronized (trace) { trace.clear(); } for (Runnable r : traceListeners) r.run(); }

    private void traced(String tool, HttpService svc, HttpMessage req, SessionRule rule, String action) {
        if (!tracing) return;
        String url = svc == null ? "" : svc.url() + (req == null ? "" : req.path());
        synchronized (trace) {
            trace.addLast(new Trace(System.currentTimeMillis(), tool == null ? "" : tool, url, rule == null ? "" : rule.name, action));
            while (trace.size() > TRACE_CAP) trace.removeFirst();
        }
        for (Runnable r : traceListeners) r.run();
    }

    public CookieJar jar()          { return jar; }
    public List<SessionRule> rules(){ return rules; }
    public List<Macro> macros()     { return macros; }

    /** The test accounts' logins: what a request is sent as an account with. No rule applies them; only a send that names the account does. */
    public List<AccountLogin> logins() { return List.copyOf(logins); }

    /** The login this account has at the site, or null; one for that very host is taken before one for every host below a domain. */
    public AccountLogin login(String account, HttpService service) {
        AccountLogin wide = null;
        for (AccountLogin l : logins) {
            if (!l.account().equals(account) || !l.covers(service)) continue;
            if (!l.host().startsWith("*.")) return l;
            wide = l;
        }
        return wide;
    }

    /** Keep a login in place of the one this account had at that site. */
    public synchronized void saveLogin(AccountLogin login) {
        int at = -1;
        for (int i = 0; i < logins.size(); i++)
            if (logins.get(i).account().equals(login.account()) && logins.get(i).site().equals(login.site())) at = i;
        if (at < 0) logins.add(login); else logins.set(at, login);
        loginsChanged();
    }

    public synchronized void removeLogin(AccountLogin login) {
        if (logins.remove(login)) loginsChanged();
    }

    private void loginsChanged() {
        if (ctx != null) ctx.touch();
        fireChanged();
    }

    private final List<Runnable> changeListeners = new CopyOnWriteArrayList<>();
    public void addChangeListener(Runnable r) { changeListeners.add(r); }
    private void fireChanged() { for (Runnable r : changeListeners) r.run(); }

    public Macro macro(String name) {
        if (name == null) return null;
        for (Macro m : macros) if (name.equals(m.name)) return m;
        return null;
    }

    // ---- SessionHook ----

    @Override public void beforeSend(String tool, HttpService svc, HttpMessage req) {
        if (svc == null || req == null || !req.isRequest()) return;
        addCookies(tool, svc, req);
        // Every rule that covers the request applies its credentials, in the order listed: a later one overrides an earlier.
        for (SessionRule r : rules) {
            if (r.auth() == SessionRule.Auth.NONE || !r.appliesTo(tool, svc)) continue;
            String done = Authentication.apply(req, svc, r);
            if (done != null) traced(tool, svc, req, r, done);
        }
        // Signatures come last, so each covers the request exactly as it leaves, credentials included.
        for (SessionRule r : rules) {
            if (r.sign() == SessionRule.Sign.NONE || !r.appliesTo(tool, svc)) continue;
            String done = Authentication.sign(req, svc, r);
            if (done != null) traced(tool, svc, req, r, done);
        }
    }

    @Override public String[] credentialHeaders() {
        List<String> names = new ArrayList<>();
        for (SessionRule r : rules) {
            if (!r.enabled) continue;
            if (r.auth() == SessionRule.Auth.API_KEY_HEADER && r.authName != null && !r.authName.isBlank()) names.add(r.authName.strip());
            RequestSignature signature = RequestSignatures.of(r.sign());
            if (signature != null) names.addAll(signature.credentialHeaders());
        }
        return names.toArray(new String[0]);
    }

    private void addCookies(String tool, HttpService svc, HttpMessage req) {
        SessionRule apply = null;
        for (SessionRule r : rules) if (r.useCookieJar && r.appliesTo(tool, svc)) { apply = r; break; }
        if (apply == null) return;
        String before = req.header("Cookie");
        String merged = jar.headerFor(svc, req, before);
        if (merged != null && !merged.isEmpty()) req.setHeader("Cookie", merged);
        traced(tool, svc, req, apply, merged == null || merged.isEmpty() || merged.equals(before)
                ? "No cookies in the jar for this request" : "Set the Cookie header from the jar: " + merged);
    }

    @Override public boolean afterResponse(String tool, HttpService svc, HttpMessage req, HttpMessage resp) {
        if (svc == null || resp == null) return false;
        if (learnsFrom(tool)) {
            jar.updateFrom(svc, resp);
            if (tracing && resp.hasHeader("Set-Cookie")) traced(tool, svc, req, null, "Updated the cookie jar from the response");
        }
        for (SessionRule r : rules) {
            if (r.appliesTo(tool, svc) && r.triggered(resp)) {
                Macro m = macro(r.macroName);
                if (m != null) {
                    traced(tool, svc, req, r, "Session invalid (status " + resp.statusCode() + "); ran macro '" + m.name + "' and resent the request");
                    runMacro(m);
                    return true; // re-auth, then retry once
                }
                traced(tool, svc, req, r, "Session invalid, but macro '" + r.macroName + "' does not exist");
            }
        }
        return false;
    }

    /** Run a macro now, logging its traffic so it is visible in the Logger. */
    public Map<String, String> runMacro(Macro m) {
        if (m == null) return Map.of();
        Macro.Recorder rec = ctx == null ? null : (svc, rq, rp) -> {
            LogEntry e = new LogEntry("session", svc, rq);
            e.setResponse(rp);
            ctx.store().add(e);
            ctx.siteMapChanged(e);
        };
        Map<String, String> vals = m.run(jar, rec);
        if (ctx != null) {
            ctx.alert("session", "ran macro '" + m.name + "'"
                    + (vals.isEmpty() ? "" : ", extracted " + vals.keySet()));
        }
        return vals;
    }

    // ---- persistence ----

    public State snapshot() {
        State s = new State();
        s.jar = jar.all();
        s.rules = new ArrayList<>(rules);
        s.macros = new ArrayList<>(macros);
        s.logins = new ArrayList<>();
        for (AccountLogin l : logins) s.logins.add(l.toMap());
        return s;
    }

    public void restore(State s) {
        if (s == null) return;
        jar.clear();
        if (s.jar != null) for (Cookie c : s.jar) jar.set(c);
        rules.clear();
        if (s.rules != null) rules.addAll(s.rules);
        macros.clear();
        if (s.macros != null) macros.addAll(s.macros);
        logins.clear();
        if (s.logins != null) for (Map<String, String> m : s.logins) {
            AccountLogin l = AccountLogin.fromMap(m);
            if (l != null) logins.add(l);
        }
    }

    public static final class State implements Serializable {
        private static final long serialVersionUID = 1L;
        public List<Cookie> jar;
        public List<SessionRule> rules;
        public List<Macro> macros;
        /** The accounts' logins, each as {@link AccountLogin#toMap} gives it; null in a project from before there were any. */
        public ArrayList<java.util.LinkedHashMap<String, String>> logins;
    }
}
