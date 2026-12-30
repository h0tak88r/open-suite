package opensuite.mcp;

import opensuite.core.Json;
import opensuite.core.SuiteContext;

import javax.swing.*;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Open Suite's own windows, seen and worked by an agent. A window is painted into a picture by the application itself, and a click or a
 * key is handed straight to the component it is meant for, so neither needs the window to be in front, the desktop's pointer to move,
 * or the system's leave to record the screen. Nothing outside Open Suite can be seen or touched.
 *
 * <p>Places are given in the window's own units, counted from the top left of its content, which are the pixels of a picture taken at
 * scale 1. An open menu or list belongs to the window it was opened from, though the system may give it one of its own: it is in that
 * window's picture and is counted from the same corner. The question asked before an agent's call, and the Agents tab, are off limits: an agent cannot widen what it may do.
 */
final class UiControl {
    /** Set on a component whose window, or on a part of one, that no agent may work. */
    static final String OFF_LIMITS = "opensuite.mcp.offLimits";
    /** Set on a component that shows an agent's token: its window is neither read nor pictured, or one agent could take another's place. */
    static final String SECRET = opensuite.session.AccountDialog.HIDDEN_FROM_AGENTS;
    /** How long a step on the event thread may take before the answer goes back without it, as when it opened a window that waits. */
    private static final int STEP_MS = 5000;
    /** The most parts of a window listed at once. */
    static final int MOST_LISTED = 600;

    /** Why a step could not be made, in words for the agent. */
    static final class Refused extends RuntimeException {
        Refused(String why) { super(why); }
    }

    private final SuiteContext context;
    private final Map<Component, Integer> ids = new WeakHashMap<>();
    private int lastId;

    /** Takes the test accounts' logins out of what is read from the window. */
    private final java.util.function.UnaryOperator<String> hide;

    UiControl(SuiteContext context, java.util.function.UnaryOperator<String> hide) {
        this.context = context;
        this.hide = hide;
    }

    // ---- the event thread ----

    /** Run a step on the event thread and wait for it. Null when the thread was too busy. */
    static <T> T onEventThread(Callable<T> step) {
        FutureTask<T> task = new FutureTask<>(step);
        SwingUtilities.invokeLater(task);
        try {
            return task.get(STEP_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused("Interrupted.");
        } catch (TimeoutException e) {
            task.cancel(false);   // a step that has not begun is not made later, after the agent was told it was not
            return null;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Refused r) throw r;
            throw new Refused("Open Suite could not do that: " + e.getCause());
        }
    }

    /** Start a step that may open a window, and give it a moment: it goes on by itself when the window waits for an answer. */
    private static void act(Runnable step) {
        var started = new java.util.concurrent.atomic.AtomicBoolean();
        FutureTask<Void> task = new FutureTask<>(() -> { started.set(true); step.run(); }, null);
        SwingUtilities.invokeLater(task);
        try {
            task.get(700, TimeUnit.MILLISECONDS);
            // What the step itself put off (a menu's action, a refresh) is let through before anyone looks.
            FutureTask<Void> after = new FutureTask<>(() -> { }, null);
            SwingUtilities.invokeLater(after);
            after.get(700, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException ignored) {
            if (task.cancel(false) && !started.get()) throw new Refused("Open Suite was too busy for that. Try again.");
            // A window opened by the step is waiting; the next look shows it.
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Refused r) throw r;
            throw new Refused("Open Suite could not do that: " + e.getCause());
        }
    }

    // ---- windows ----

    private int idOf(Component c) { return ids.computeIfAbsent(c, k -> ++lastId); }

    private Component byId(int id) {
        for (Map.Entry<Component, Integer> e : ids.entrySet()) if (e.getValue() == id) return e.getKey();
        return null;
    }

    /** The windows on show, the main one first. */
    private List<Window> windows() {
        List<Window> out = new ArrayList<>();
        Frame main = context.frame();
        if (main != null) out.add(main);
        for (Window w : Window.getWindows()) if (w != main && !(w instanceof JWindow) && w.isShowing() && rootOf(w) != null) out.add(w);
        return out;
    }

    /** The open menus, lists and the like that float over a window, the topmost last. */
    private static List<JWindow> floating(Window over) {
        List<JWindow> out = new ArrayList<>();
        for (Window w : Window.getWindows()) {
            if (!(w instanceof JWindow j) || w == over || !w.isShowing()) continue;
            Window owner = w.getOwner();
            while (owner instanceof JWindow && owner != over) owner = owner.getOwner();
            if (owner == over && over.isShowing()) out.add(j);
        }
        return out;
    }

    /** Where a floating window begins, counted from the top left of the window it floats over. */
    private static Point offset(JWindow floating, JRootPane over) {
        Point at = floating.getRootPane().getLocationOnScreen(), from = over.getLocationOnScreen();
        return new Point(at.x - from.x, at.y - from.y);
    }

    private static JRootPane rootOf(Window w) { return w instanceof RootPaneContainer r ? r.getRootPane() : null; }

    /** The window an id names, or with none the one that is waiting for an answer, or else the main one. */
    private Window window(Integer id) {
        if (id != null) {
            if (byId(id) instanceof Window w && w.isDisplayable()) return w;
            throw new Refused("No open window has the number " + id + ". ui_snapshot lists them.");
        }
        Window modal = modal();
        if (modal != null) return modal;
        List<Window> all = windows();
        if (all.isEmpty()) throw new Refused("Open Suite has no window in this session.");
        return all.get(0);
    }

    /** The dialog on top that keeps the other windows from being used, or null. */
    private static Window modal() {
        Dialog top = null;
        for (Window w : Window.getWindows()) if (w instanceof Dialog d && d.isShowing() && d.isModal()) top = d;
        return top;
    }

    private static String titleOf(Window w) {
        return w instanceof Frame f ? f.getTitle() : w instanceof Dialog d ? d.getTitle() : "";
    }

    private static boolean offLimits(Component c) {
        for (Component k = c; k != null; k = k.getParent()) {
            if (k instanceof AgentsTool.AgentsPanel || k instanceof JComponent jc && Boolean.TRUE.equals(jc.getClientProperty(OFF_LIMITS))) return true;
            if (k instanceof JPopupMenu menu && menu.getInvoker() != null && offLimits(menu.getInvoker())) return true;   // a menu goes with what opened it
            if (k instanceof Window w) return rootOf(w) != null && holds(rootOf(w), OFF_LIMITS);
        }
        return false;
    }

    private static boolean holds(Container root, String mark) {
        for (Component k : root.getComponents()) {
            if (k instanceof JComponent jc && Boolean.TRUE.equals(jc.getClientProperty(mark))) return true;
            if (k instanceof Container c && holds(c, mark)) return true;
        }
        return false;
    }

    private static void mayRead(Window w) {
        if (w != null && rootOf(w) != null && holds(rootOf(w), SECRET)) throw new Refused("That window shows an agent's token or an account's login, which is for the person only.");
    }

    /** Refuse a step on something no agent may work, something off, or something behind a dialog that waits. */
    private static void mayWork(Component c) {
        if (offLimits(c)) throw new Refused("The Agents tab and the questions about agents are the person's own to use.");
        Window w = c instanceof Window own ? own : SwingUtilities.getWindowAncestor(c);
        Window modal = modal();
        for (Window k = w; modal != null && k != modal; k = k.getOwner())
            if (k == null) throw new Refused("The window \"" + titleOf(modal) + "\" is waiting for an answer first.");
    }

    // ---- a picture ----

    record Picture(BufferedImage image, String window, int width, int height) {}

    /** A window, or one part of it, painted at a scale. */
    Picture picture(Integer window, Integer part, double scale) {
        Picture p = onEventThread(() -> {
            Component c;
            if (part != null) {
                c = byId(part);
                if (c == null || !c.isShowing()) throw new Refused("Nothing on show has the number " + part + ". Take a new ui_snapshot.");
            } else c = rootOf(window(window));
            Window w = c instanceof Window own ? own : SwingUtilities.getWindowAncestor(c);
            mayRead(w);
            if (c.getWidth() < 1 || c.getHeight() < 1) throw new Refused("That has no size to paint.");
            c.validate();
            if (part != null || w == null) return new Picture(paint(c, scale), w == null ? "" : titleOf(w), c.getWidth(), c.getHeight());
            JRootPane root = rootOf(w);
            List<JWindow> over = floating(w);
            int width = root.getWidth(), height = root.getHeight();
            for (JWindow f : over) {
                Point at = offset(f, root);
                width = Math.max(width, at.x + f.getRootPane().getWidth());
                height = Math.max(height, at.y + f.getRootPane().getHeight());
            }
            BufferedImage image = canvas(root, width, height, scale);
            paint(root, image, new Point(), scale);
            for (JWindow f : over) paint(f.getRootPane(), image, offset(f, root), scale);
            return new Picture(image, titleOf(w), width, height);
        });
        if (p == null) throw new Refused("Open Suite was too busy to paint its window.");
        return p;
    }

    static BufferedImage paint(Component c, double scale) {
        BufferedImage image = canvas(c, c.getWidth(), c.getHeight(), scale);
        paint(c, image, new Point(), scale);
        return image;
    }

    private static BufferedImage canvas(Component c, int width, int height, double scale) {
        int w = Math.max(1, (int) Math.ceil(width * scale)), h = Math.max(1, (int) Math.ceil(height * scale));
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(c.getBackground() == null ? Color.WHITE : c.getBackground());
        g.fillRect(0, 0, w, h);
        g.dispose();
        return image;
    }

    private static void paint(Component c, BufferedImage image, Point at, double scale) {
        Graphics2D g = image.createGraphics();
        // Without this the parts are painted at scale 1 and stretched, which blurs text at any other scale.
        RepaintManager manager = RepaintManager.currentManager(c);
        boolean buffered = manager.isDoubleBufferingEnabled();
        manager.setDoubleBufferingEnabled(false);
        try {
            g.scale(scale, scale);
            g.translate(at.x, at.y);
            g.clipRect(0, 0, c.getWidth(), c.getHeight());
            c.paint(g);
        } finally {
            manager.setDoubleBufferingEnabled(buffered);
            g.dispose();
        }
    }

    /** Bring a tool's tab to the front. */
    void openTool(String name) {
        Boolean there = onEventThread(() -> {
            if (!(context.frame() instanceof opensuite.ui.SuiteFrame f)) throw new Refused("Open Suite has no window in this session.");
            f.selectTool(name.toLowerCase(Locale.ROOT));
            return f.selectedTool().equalsIgnoreCase(name);
        });
        if (Boolean.FALSE.equals(there)) throw new Refused("There is no tool called " + name + ". Tools: "
                + String.join(", ", context.tools().stream().map(opensuite.core.ToolModule::name).toList()) + ".");
    }

    // ---- what is on show ----

    /** The windows, and the parts of one of them that can be read or worked, as JSON. */
    String snapshot(Integer window, boolean labels) {
        String s = onEventThread(() -> {
            Window shown = window(window);
            mayRead(shown);
            var list = new java.util.StringJoiner(",");
            for (Window w : windows()) {
                JRootPane root = rootOf(w);
                list.add("{\"id\":" + idOf(w) + ",\"title\":" + Json.quote(titleOf(w)) + ",\"width\":" + root.getWidth() + ",\"height\":" + root.getHeight()
                        + ",\"modal\":" + (w instanceof Dialog d && d.isModal()) + "}");
            }
            List<String> parts = new ArrayList<>();
            boolean cut = !walk(rootOf(shown), rootOf(shown), new Point(), labels, parts);
            for (JWindow f : floating(shown)) if (!cut) cut = !walk(f.getRootPane(), f.getRootPane(), offset(f, rootOf(shown)), labels, parts);
            return "{\"windows\":[" + list + "],\"window\":" + idOf(shown) + ",\"parts\":[" + String.join(",", parts) + "],\"cut\":" + cut + "}";
        });
        if (s == null) throw new Refused("Open Suite was too busy to be read.");
        return s;
    }

    /** List a part and what is in it; false once the list is full. */
    private boolean walk(Component c, JRootPane root, Point from, boolean labels, List<String> out) {
        if (!c.isVisible() || c.getWidth() < 1 || c.getHeight() < 1) return true;
        Rectangle seen = SwingUtilities.convertRectangle(c.getParent() == null ? c : c.getParent(), c.getBounds(), root);
        seen.translate(from.x, from.y);
        Rectangle clip = c instanceof JComponent jc ? jc.getVisibleRect() : new Rectangle(c.getSize());
        if (clip.isEmpty()) return true;   // scrolled out of sight
        String line = describe(c, seen, labels);
        if (line != null) {
            if (out.size() >= MOST_LISTED) return false;
            out.add(line);
        }
        if (c instanceof JTable || c instanceof JTree || c instanceof JList<?> || c instanceof JComboBox<?> || c instanceof JSpinner) return true;
        if (c instanceof Container k) for (Component child : k.getComponents()) if (!walk(child, root, from, labels, out)) return false;
        return true;
    }

    /** One part as JSON, or null when it is only a holder of others. */
    private String describe(Component c, Rectangle at, boolean labels) {
        String kind, more = "";
        if (c instanceof JMenuItem m) {
            kind = m instanceof JMenu ? "menu" : "menuItem";
            more = text(m.getText()) + (m instanceof JCheckBoxMenuItem || m instanceof JRadioButtonMenuItem ? ",\"selected\":" + m.isSelected() : "");
        } else if (c instanceof AbstractButton b) {
            kind = b instanceof JRadioButton ? "radio" : b instanceof JCheckBox ? "checkbox" : b instanceof JToggleButton ? "toggle" : "button";
            more = text(b.getText()) + (b instanceof JToggleButton ? ",\"selected\":" + b.isSelected() : "");
        } else if (c instanceof JTextComponent t) {
            kind = "text";
            more = t instanceof JPasswordField ? ",\"password\":true" : text(beginning(t)) + ",\"length\":" + t.getDocument().getLength();
            more += ",\"editable\":" + t.isEditable();
        } else if (c instanceof JComboBox<?> b) {
            kind = "combo";
            List<String> items = new ArrayList<>();
            for (int i = 0; i < Math.min(40, b.getItemCount()); i++) items.add(Json.quote(cut(String.valueOf(b.getItemAt(i)), 80)));
            more = ",\"value\":" + Json.quote(String.valueOf(b.getSelectedItem())) + ",\"items\":[" + String.join(",", items) + "]";
        } else if (c instanceof JTabbedPane t) {
            kind = "tabs";
            List<String> titles = new ArrayList<>();
            for (int i = 0; i < Math.min(200, t.getTabCount()); i++) titles.add(Json.quote(cut(t.getTitleAt(i), 80)));
            more = ",\"selectedIndex\":" + t.getSelectedIndex() + ",\"items\":[" + String.join(",", titles) + "]";
        } else if (c instanceof JTable t) {
            kind = "table";
            List<String> names = new ArrayList<>();
            for (int i = 0; i < t.getColumnCount(); i++) names.add(Json.quote(t.getColumnName(i)));
            more = ",\"columns\":[" + String.join(",", names) + "],\"rows\":" + t.getRowCount() + ",\"selectedRow\":" + t.getSelectedRow()
                    + ",\"shownRows\":[" + shownRows(t) + "]";
        } else if (c instanceof JTree t) {
            kind = "tree";
            List<String> rows = new ArrayList<>();
            for (int i = 0; i < Math.min(60, t.getRowCount()); i++)
                rows.add(Json.quote("  ".repeat(Math.max(0, t.getPathForRow(i).getPathCount() - 1)) + cut(String.valueOf(t.getPathForRow(i).getLastPathComponent()), 100)));
            more = ",\"rows\":" + t.getRowCount() + ",\"selectedRow\":" + (t.getSelectionCount() == 0 ? -1 : t.getLeadSelectionRow()) + ",\"items\":[" + String.join(",", rows) + "]";
        } else if (c instanceof JList<?> l) {
            kind = "list";
            List<String> items = new ArrayList<>();
            for (int i = 0; i < Math.min(60, l.getModel().getSize()); i++) items.add(Json.quote(cut(String.valueOf(l.getModel().getElementAt(i)), 100)));
            more = ",\"rows\":" + l.getModel().getSize() + ",\"selectedRow\":" + l.getSelectedIndex() + ",\"items\":[" + String.join(",", items) + "]";
        } else if (c instanceof JSpinner s) {
            kind = "spinner";
            more = ",\"value\":" + Json.quote(String.valueOf(s.getValue()));
        } else if (c instanceof JSlider s) {
            kind = "slider";
            more = ",\"value\":" + s.getValue() + ",\"minimum\":" + s.getMinimum() + ",\"maximum\":" + s.getMaximum();
        } else if (c instanceof JLabel l && l.getText() != null && !l.getText().isBlank() && (labels || l.getMouseListeners().length > 0)) {
            kind = "label";
            more = text(cut(l.getText(), 200));
        } else return null;
        String tip = c instanceof JComponent jc ? jc.getToolTipText() : null;
        return "{\"id\":" + idOf(c) + ",\"kind\":\"" + kind + "\"" + more + (tip == null || tip.isBlank() ? "" : ",\"tip\":" + Json.quote(cut(tip, 120)))
                + ",\"x\":" + at.x + ",\"y\":" + at.y + ",\"width\":" + at.width + ",\"height\":" + at.height + (c.isEnabled() ? "" : ",\"enabled\":false") + "}";
    }

    /** The rows of a table that are in sight, as text, each with its number. */
    private String shownRows(JTable t) {
        Rectangle seen = t.getVisibleRect();
        int first = Math.max(0, t.rowAtPoint(seen.getLocation())), last = t.rowAtPoint(new Point(seen.x, seen.y + seen.height - 1));
        if (last < 0) last = t.getRowCount() - 1;
        List<String> rows = new ArrayList<>();
        for (int r = first; r <= last && rows.size() < 60; r++) {
            List<String> cells = new ArrayList<>();
            for (int k = 0; k < t.getColumnCount(); k++) {
                Object v = t.getValueAt(r, k);
                cells.add(Json.quote(v == null ? "" : cut(String.valueOf(v), 120)));
            }
            rows.add("{\"row\":" + r + ",\"cells\":[" + String.join(",", cells) + "]}");
        }
        return String.join(",", rows);
    }

    private static String text(String s) { return s == null || s.isEmpty() ? "" : ",\"text\":" + Json.quote(s); }

    /** The first of a text part's text: a whole response is read with its own tools. */
    private String beginning(JTextComponent t) {
        int length = t.getDocument().getLength();
        try { return cut(t.getText(0, Math.min(20_000, length)), 200); }
        catch (javax.swing.text.BadLocationException e) { return ""; }
    }

    /** Shortened; a test account's login is taken out first, as it is no longer found once it is cut. */
    private String cut(String text, int most) {
        String s = text == null ? "" : hide.apply(text);
        return s.length() <= most ? s : s.substring(0, most) + "...";
    }

    // ---- working a part ----

    /** Where a step goes: a part by its number, or the deepest part at a place in a window. */
    record Place(Component component, Point at) {}

    private Place place(Integer window, Integer part, Integer x, Integer y) {
        if (part != null) {
            Component c = byId(part);
            if (c == null || !c.isShowing()) throw new Refused("Nothing on show has the number " + part + ". Take a new ui_snapshot.");
            Rectangle seen = c instanceof JComponent jc && !jc.getVisibleRect().isEmpty() ? jc.getVisibleRect() : new Rectangle(c.getSize());
            Point at = x != null && y != null ? new Point(x, y) : new Point(seen.x + seen.width / 2, seen.y + seen.height / 2);
            return new Place(c, at);
        }
        if (x == null || y == null) throw new Refused("Give a part's id, or x and y.");
        Window in = window(window);
        JRootPane root = rootOf(in);
        Point at = new Point(x, y);
        for (JWindow f : floating(in).reversed()) {
            Point from = offset(f, rootOf(in));
            if (!new Rectangle(from, f.getRootPane().getSize()).contains(x, y)) continue;
            root = f.getRootPane();
            at.translate(-from.x, -from.y);
            break;
        }
        Component c = SwingUtilities.getDeepestComponentAt(root, at.x, at.y);
        if (c == null) throw new Refused("There is nothing at " + x + ", " + y + ": the window is " + root.getWidth() + " by " + root.getHeight() + ".");
        // As the mouse finds it: a part that listens for no mouse lets the click through to what holds it.
        while (c.getParent() != null && c != root && c.getMouseListeners().length == 0 && c.getMouseMotionListeners().length == 0) c = c.getParent();
        return new Place(c, SwingUtilities.convertPoint(root, at, c));
    }

    /** Click a part or a place. Returns what was clicked. */
    String click(Integer window, Integer part, Integer x, Integer y, String button, int count, int modifiers) {
        String[] what = { "" };
        act(() -> {
            Place p = place(window, part, x, y);
            Component c = p.component();
            mayWork(c);
            if (!c.isEnabled()) throw new Refused("That is switched off just now.");
            what[0] = name(c);
            boolean left = button.equals("left");
            if (c instanceof JMenuItem item && !(c instanceof JMenu) && left) {
                MenuSelectionManager.defaultManager().clearSelectedPath();
                item.doClick(0);
                return;
            }
            // A plain button named by its number is pressed as the keyboard would press it, wherever it is.
            if (c instanceof AbstractButton b && !(c instanceof JMenu) && left && part != null && x == null && modifiers == 0 && count == 1) {
                b.doClick(0);
                return;
            }
            mouse(c, p.at(), button, count, modifiers);
        });
        return what[0];
    }

    private static void mouse(Component c, Point at, String button, int count, int modifiers) {
        int which = switch (button) { case "right" -> MouseEvent.BUTTON3; case "middle" -> MouseEvent.BUTTON2; default -> MouseEvent.BUTTON1; };
        int down = InputEvent.getMaskForButton(which) | modifiers;
        boolean popup = which == MouseEvent.BUTTON3;
        // The popup's trigger is the press on Linux and macOS and the release on Windows; a menu opened twice would close again.
        boolean onRelease = popup && opensuite.core.Os.WINDOWS;
        if (c.isFocusable() && c.isEnabled()) c.requestFocusInWindow();
        long now = System.currentTimeMillis();
        Component target = c;
        target.dispatchEvent(new MouseEvent(target, MouseEvent.MOUSE_MOVED, now, modifiers, at.x, at.y, 0, false, MouseEvent.NOBUTTON));
        for (int i = 1; i <= count; i++) {
            target.dispatchEvent(new MouseEvent(target, MouseEvent.MOUSE_PRESSED, now, down, at.x, at.y, i, popup && !onRelease, which));
            target.dispatchEvent(new MouseEvent(target, MouseEvent.MOUSE_RELEASED, now, modifiers, at.x, at.y, i, onRelease, which));
            target.dispatchEvent(new MouseEvent(target, MouseEvent.MOUSE_CLICKED, now, modifiers, at.x, at.y, i, false, which));
        }
    }

    /** Give a part a value: text in a field, on or off, the choice of a list, the row of a table, the tab of a strip. */
    void set(int part, String text, Boolean selected, Integer index) {
        act(() -> {
            Component c = place(null, part, null, null).component();
            mayWork(c);
            if (!c.isEnabled()) throw new Refused("That is switched off just now.");
            if (c instanceof JTextComponent t && text != null) {
                if (!t.isEditable()) throw new Refused("That text cannot be changed.");
                t.setText(text);
                if (t instanceof JTextField f) f.postActionEvent();
            } else if (c instanceof AbstractButton b && selected != null) {
                if (b.isSelected() != selected) b.doClick(0);
            } else if (c instanceof JComboBox<?> b && (text != null || index != null)) {
                int i = index != null ? index : indexOf(b, text);
                if (i >= 0 && i < b.getItemCount()) b.setSelectedIndex(i);
                else if (text != null && b.isEditable()) b.setSelectedItem(text);
                else throw new Refused("That list has no such choice.");
            } else if (c instanceof JTabbedPane t && (text != null || index != null)) {
                int i = index != null ? index : t.indexOfTab(text);
                if (i < 0 || i >= t.getTabCount()) throw new Refused("There is no such tab.");
                t.setSelectedIndex(i);
            } else if (c instanceof JTable t && index != null) {
                if (index < 0 || index >= t.getRowCount()) throw new Refused("There is no such row.");
                t.setRowSelectionInterval(index, index);
                t.scrollRectToVisible(t.getCellRect(index, 0, true));
            } else if (c instanceof JTree t && index != null) {
                if (index < 0 || index >= t.getRowCount()) throw new Refused("There is no such row.");
                t.setSelectionRow(index);
                t.scrollRowToVisible(index);
            } else if (c instanceof JList<?> l && index != null) {
                if (index < 0 || index >= l.getModel().getSize()) throw new Refused("There is no such row.");
                l.setSelectedIndex(index);
                l.ensureIndexIsVisible(index);
            } else if (c instanceof JSpinner s && text != null) {
                try {
                    ((JSpinner.DefaultEditor) s.getEditor()).getTextField().setText(text);
                    s.commitEdit();
                } catch (java.text.ParseException | ClassCastException e) { throw new Refused("That is not a value it takes."); }
            } else if (c instanceof JSlider s && index != null) {
                s.setValue(index);
            } else throw new Refused("That cannot be set this way. Text takes text; a checkbox takes selected; a combo or tabs take text or index; a table, tree or list takes index.");
        });
    }

    private static int indexOf(JComboBox<?> b, String text) {
        for (int i = 0; i < b.getItemCount(); i++) if (String.valueOf(b.getItemAt(i)).equalsIgnoreCase(text)) return i;
        return -1;
    }

    /** Type text where the keyboard is, or in a part, as keys typed one by one. */
    void type(Integer part, String text) {
        act(() -> {
            Component c = part == null ? focus() : place(null, part, null, null).component();
            mayWork(c);
            if (c instanceof JTextComponent t && t.isEditable() && t.isEnabled()) { t.replaceSelection(text); return; }
            for (int i = 0; i < text.length(); i++)
                c.dispatchEvent(new KeyEvent(c, KeyEvent.KEY_TYPED, System.currentTimeMillis(), 0, KeyEvent.VK_UNDEFINED, text.charAt(i)));
        });
    }

    /** Press a key, such as "ENTER", "ctrl SPACE" or "meta shift F", where the keyboard is or in a part. */
    void key(Integer part, String key) {
        int space = key.strip().lastIndexOf(' ');
        String name = key.strip().substring(space + 1).toUpperCase(Locale.ROOT);
        String before = space < 0 ? "" : key.strip().substring(0, space + 1).toLowerCase(Locale.ROOT).replace("cmd ", "meta ").replace("control ", "ctrl ");
        KeyStroke stroke = KeyStroke.getKeyStroke(before + name);
        if (stroke == null) throw new Refused("That is not a key. Write it as in \"ENTER\", \"ctrl SPACE\" or \"meta shift F\".");
        act(() -> {
            // An open menu takes the keyboard only while Open Suite is in front, so it is closed here.
            if (part == null && stroke.getKeyCode() == KeyEvent.VK_ESCAPE && MenuSelectionManager.defaultManager().getSelectedPath().length > 0) {
                MenuSelectionManager.defaultManager().clearSelectedPath();
                return;
            }
            Component c = part == null ? focus() : place(null, part, null, null).component();
            mayWork(c);
            int code = stroke.getKeyCode(), mods = stroke.getModifiers() & 0xFFC0;   // the old masks are the low bits of the same number
            char ch = mods == 0 ? switch (code) { case KeyEvent.VK_ENTER -> '\n'; case KeyEvent.VK_TAB -> '\t'; case KeyEvent.VK_BACK_SPACE -> '\b';
                case KeyEvent.VK_ESCAPE -> (char) 27; case KeyEvent.VK_DELETE -> (char) 127; case KeyEvent.VK_SPACE -> ' ';
                default -> code >= KeyEvent.VK_0 && code <= KeyEvent.VK_Z ? Character.toLowerCase((char) code) : KeyEvent.CHAR_UNDEFINED; } : KeyEvent.CHAR_UNDEFINED;
            long now = System.currentTimeMillis();
            c.dispatchEvent(new KeyEvent(c, KeyEvent.KEY_PRESSED, now, mods, code, ch));
            if (ch != KeyEvent.CHAR_UNDEFINED) c.dispatchEvent(new KeyEvent(c, KeyEvent.KEY_TYPED, now, mods, KeyEvent.VK_UNDEFINED, ch));
            c.dispatchEvent(new KeyEvent(c, KeyEvent.KEY_RELEASED, now, mods, code, ch));
        });
    }

    /** The part the keyboard is in, or was in when Open Suite was last in front. */
    private Component focus() {
        Window w = window(null);
        for (JWindow f : floating(w)) if (f.isFocusableWindow()) w = f;   // such as the search of actions, which takes what is typed
        Component c = w.getMostRecentFocusOwner();
        return c != null ? c : rootOf(w);
    }

    /** Turn the wheel over a part or a place: a positive number of notches goes down. */
    void scroll(Integer window, Integer part, Integer x, Integer y, int notches) {
        act(() -> {
            Place p = place(window, part, x, y);
            mayWork(p.component());
            Component c = p.component();
            JScrollPane pane = c instanceof JScrollPane own ? own : (JScrollPane) SwingUtilities.getAncestorOfClass(JScrollPane.class, c);
            if (pane == null) throw new Refused("Nothing there scrolls.");
            pane.dispatchEvent(new MouseWheelEvent(pane, MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), 0, 1, 1, 0, false,
                    MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, notches));
        });
    }

    /** Choose from the menu bar by the names on the way, such as "Repeater" then "Send all tabs in parallel". */
    void menu(List<String> path) {
        act(() -> {
            if (!(context.frame() instanceof JFrame f)) throw new Refused("Open Suite has no window in this session.");
            mayWork(f);
            JMenuBar bar = menuBar(f);
            if (bar == null) throw new Refused("The window has no menu bar.");
            MenuElement[] level = bar.getSubElements();
            for (int i = 0; i < path.size(); i++) {
                JMenuItem item = named(level, path.get(i));
                if (item == null) throw new Refused("There is no \"" + path.get(i) + "\" there. Choices: " + String.join(", ", names(level)) + ".");
                if (i == path.size() - 1 && !(item instanceof JMenu)) {
                    if (!item.isEnabled()) throw new Refused("That menu item is switched off just now.");
                    item.doClick(0);
                    return;
                }
                if (!(item instanceof JMenu menu)) throw new Refused("\"" + path.get(i) + "\" is not a menu.");
                // Some menus are filled as they open.
                for (var l : menu.getMenuListeners()) l.menuSelected(new javax.swing.event.MenuEvent(menu));
                level = menu.getPopupMenu().getSubElements();
            }
            throw new Refused("That is a menu. Choices: " + String.join(", ", names(level)) + ".");
        });
    }

    private static JMenuBar menuBar(JFrame f) {
        if (f.getJMenuBar() != null) return f.getJMenuBar();
        return find(f.getRootPane(), JMenuBar.class);   // the title bar holds it when the two are one
    }

    private static <T extends Component> T find(Container c, Class<T> type) {
        for (Component k : c.getComponents()) {
            if (type.isInstance(k)) return type.cast(k);
            if (k instanceof Container inner) { T t = find(inner, type); if (t != null) return t; }
        }
        return null;
    }

    private static List<String> names(MenuElement[] level) {
        List<String> out = new ArrayList<>();
        for (MenuElement e : level) if (e instanceof JMenuItem m && m.getText() != null) out.add(m.getText());
        return out;
    }

    private static JMenuItem named(MenuElement[] level, String name) {
        String want = plain(name);
        for (MenuElement e : level) if (e instanceof JMenuItem m && plain(m.getText()).equals(want)) return m;
        return null;
    }

    private static String plain(String s) { return s == null ? "" : s.replace("...", "").replace("\u2026", "").strip().toLowerCase(Locale.ROOT); }

    private String name(Component c) {
        String s = c instanceof AbstractButton b ? b.getText() : c instanceof JLabel l ? l.getText() : null;
        if ((s == null || s.isBlank()) && c instanceof JComponent jc) s = jc.getToolTipText();
        String type = c.getClass().getSimpleName();
        if (type.isEmpty()) type = c.getClass().getSuperclass().getSimpleName();
        return type + (s == null || s.isBlank() ? "" : " \"" + cut(s, 80) + "\"");
    }
}
