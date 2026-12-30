package opensuite.session;

import opensuite.core.HttpMessage;
import opensuite.core.HttpService;
import opensuite.ui.Ui;

import javax.swing.*;
import java.awt.*;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Where the person gives a test account its login: from a request they have sent as it, or by hand. */
public final class AccountDialog {
    /** On a window an agent's window tools neither read, picture nor work; see UiControl.SECRET. */
    public static final String HIDDEN_FROM_AGENTS = "opensuite.mcp.secret";

    private AccountDialog() {}

    /** Save the login of a request: the account it is of is asked, and what is saved can be changed first. */
    public static void save(Component over, SessionManager sessions, HttpService service, HttpMessage request) {
        AccountLogin found;
        try {
            found = AccountLogin.of(nextName(sessions.logins()), service, request, null);
        } catch (IllegalArgumentException e) {
            JOptionPane.showMessageDialog(over, e.getMessage(), "Save login", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        ask(over, sessions, found, null);
    }

    /** Add a login by hand, or change the one given. */
    static void edit(Component over, SessionManager sessions, AccountLogin login) { ask(over, sessions, login, login); }

    /** A, B, C and so on, the first that no account has yet. */
    static String nextName(List<AccountLogin> logins) {
        for (char c = 'A'; c <= 'Z'; c++) {
            String name = String.valueOf(c);
            if (logins.stream().noneMatch(l -> l.account().equals(name))) return name;
        }
        return "Account";
    }

    private static void ask(Component over, SessionManager sessions, AccountLogin shown, AccountLogin replaced) {
        JTextField name = Ui.field(shown == null ? nextName(sessions.logins()) : shown.account());
        JTextField site = Ui.field(shown == null ? "https://" : shown.site());
        JTextArea headers = new JTextArea(shown == null ? "Cookie: " : text(shown.headers()), 6, 48);
        headers.setFont(Ui.MONO);
        headers.setLineWrap(true);
        JPanel form = Ui.form("Account", name, "Site", site, "Login headers", new JScrollPane(headers));
        form.putClientProperty(HIDDEN_FROM_AGENTS, Boolean.TRUE);
        while (JOptionPane.showConfirmDialog(over, form, "Test account", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
            try {
                AccountLogin login = AccountLogin.at(name.getText(), site.getText(), parse(headers.getText()));
                if (replaced != null) sessions.removeLogin(replaced);
                sessions.saveLogin(login);
                return;
            } catch (IllegalArgumentException e) {
                JOptionPane.showMessageDialog(over, e.getMessage(), "Test account", JOptionPane.WARNING_MESSAGE);
            }
        }
    }

    private static String text(Map<String, String> headers) {
        StringBuilder out = new StringBuilder();
        headers.forEach((k, v) -> out.append(k).append(": ").append(v).append('\n'));
        return out.toString().strip();
    }

    /** Header lines as they stand in a request. */
    static Map<String, String> parse(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : text.split("\\R")) {
            if (line.isBlank()) continue;
            int colon = line.indexOf(':');
            if (colon < 1) throw new IllegalArgumentException("Each line is a header, written as Name: value.");
            out.put(line.substring(0, colon).strip(), line.substring(colon + 1).strip());
        }
        return out;
    }
}
