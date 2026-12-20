package io.hqlbridge.ui;

import com.formdev.flatlaf.*;
import io.hqlbridge.project.Project;
import io.hqlbridge.sql.Format;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.*;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.prefs.Preferences;
import javax.swing.*;
import javax.swing.event.*;
import javax.swing.table.DefaultTableModel;
import javax.swing.tree.*;
import org.fife.ui.rsyntaxtextarea.*;
import org.fife.ui.rtextarea.RTextScrollPane;

/** Main window: project on top, queries and entities on the left, the two editors on the right. */
public final class MainWindow extends JFrame {
    private static final String[] DATABASES = {"Détectée", "postgresql", "mysql", "mariadb", "oracle", "sqlserver", "h2"};

    private final Preferences prefs = Preferences.userNodeForPackage(MainWindow.class);
    private final JComboBox<String> path = new JComboBox<>();
    private final JComboBox<String> db = new JComboBox<>(DATABASES);
    private final JTextField jdk = new JTextField(16);
    private final JCheckBox compile = new JCheckBox("Compiler avant de charger", true);
    private final JButton load = new JButton("Charger"), convert = new JButton("Convertir"), copy = new JButton("Copier"), reuse = new JButton("Reprendre le résultat");
    private final JToggleButton toSql = new JToggleButton("HQL → SQL", true), toHql = new JToggleButton("SQL → HQL");
    private final RSyntaxTextArea input = editor(true), output = editor(false);
    private final JLabel inputTitle = title("HQL"), outputTitle = title("SQL"), status = new JLabel("Choisis un projet Maven ou Gradle, ou un JAR/WAR.");
    private final JTextArea messages = new JTextArea(4, 20);
    private final JTextField search = new JTextField(), tenant = new JTextField(8), limit = new JTextField(5), offset = new JTextField(5);
    private final DefaultListModel<Map<String, Object>> queries = new DefaultListModel<>();
    private final JList<Map<String, Object>> queryList = new JList<>(queries);
    private final JTree entities = new JTree(new DefaultMutableTreeNode("Aucun projet"));
    private final DefaultTableModel params = model(1, "Paramètre", "Valeur", "Type"), filters = model(2, "Actif", "Filtre", "Valeur", "Type");
    private final JTabbedPane context = new JTabbedPane();

    private Project project;
    private String entity;

    public static void launch() {
        System.setProperty("apple.laf.useScreenMenuBar", "true");
        System.setProperty("apple.awt.application.name", "HQL Bridge");
        SwingUtilities.invokeLater(() -> {
            theme();
            new MainWindow().setVisible(true);
        });
    }

    static void theme() {
        boolean dark = false;
        try {
            String[] cmd = System.getProperty("os.name").startsWith("Mac") ? new String[]{"defaults", "read", "-g", "AppleInterfaceStyle"}
                    : new String[]{"reg", "query", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", "/v", "AppsUseLightTheme"};
            String s = new String(new ProcessBuilder(cmd).redirectErrorStream(true).start().getInputStream().readAllBytes());
            dark = s.trim().equals("Dark") || s.contains("0x0");
        } catch (Exception ignored) { }
        if (dark) FlatDarkLaf.setup(); else FlatLightLaf.setup();
        UIManager.put("Component.arc", 8);
        UIManager.put("Button.arc", 8);
    }

    MainWindow() {
        super("HQL Bridge");
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { if (project != null) project.close(); }));
        JPanel root = new JPanel(new BorderLayout(0, 8));
        root.setBorder(BorderFactory.createEmptyBorder(10, 12, 8, 12));
        root.add(top(), BorderLayout.NORTH);
        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left(), right());
        split.setDividerLocation(300);
        split.setBorder(null);
        root.add(split);
        root.add(status, BorderLayout.SOUTH);
        setContentPane(root);
        setSize(1240, 820);
        setMinimumSize(new Dimension(900, 600));
        setLocationRelativeTo(null);

        getRootPane().registerKeyboardAction(e -> convert(), KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx()), JComponent.WHEN_IN_FOCUSED_WINDOW);
        direction();
        enableConversion(false);
    }

    // ---- layout ---------------------------------------------------------------------------

    private JComponent top() {
        path.setEditable(true);
        path.setPrototypeDisplayValue("x".repeat(40));
        for (String p : prefs.get("recent", "").split("\n")) if (!p.isBlank()) path.addItem(p);
        JButton browse = new JButton("Parcourir…");
        browse.addActionListener(e -> browse());
        load.addActionListener(e -> load());
        load.putClientProperty("JButton.buttonType", "default");
        jdk.setToolTipText("Laisse vide pour utiliser le Java de l'application");
        jdk.putClientProperty("JTextField.placeholderText", "JDK de l'application");
        jdk.setText(prefs.get("jdk", ""));
        db.setToolTipText("Base visée par le SQL");

        JPanel first = new JPanel(new BorderLayout(8, 0)), buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        first.add(new JLabel("Projet"), BorderLayout.WEST);
        first.add(path);
        buttons.add(browse);
        buttons.add(load);
        first.add(buttons, BorderLayout.EAST);
        JPanel second = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        second.add(new JLabel("Base"));
        second.add(db);
        second.add(new JLabel("JDK"));
        second.add(jdk);
        second.add(compile);
        JPanel p = new JPanel(new GridLayout(2, 1, 0, 6));
        p.add(first);
        p.add(second);
        return p;
    }

    private JComponent left() {
        search.putClientProperty("JTextField.placeholderText", "Rechercher une requête");
        search.getDocument().addDocumentListener(new Listener(this::filterQueries));
        queryList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        queryList.setCellRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean sel, boolean focus) {
                Map<?, ?> q = (Map<?, ?>) v;
                super.getListCellRendererComponent(l, q.get("label") + (Boolean.TRUE.equals(q.get("native")) ? "  · SQL" : ""), i, sel, focus);
                setToolTipText(q.get("label").toString());
                return this;
            }
        });
        queryList.addListSelectionListener(e -> { if (!e.getValueIsAdjusting() && queryList.getSelectedValue() != null) open(queryList.getSelectedValue()); });
        JPanel list = new JPanel(new BorderLayout(0, 6));
        list.setBorder(BorderFactory.createEmptyBorder(6, 0, 0, 0));
        list.add(search, BorderLayout.NORTH);
        list.add(new JScrollPane(queryList));
        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Requêtes", list);
        tabs.addTab("Entités", new JScrollPane(entities));
        return tabs;
    }

    private JComponent right() {
        ButtonGroup g = new ButtonGroup();
        g.add(toSql);
        g.add(toHql);
        toSql.addActionListener(e -> { entity = null; direction(); });
        toHql.addActionListener(e -> { entity = null; direction(); });
        convert.addActionListener(e -> convert());
        convert.setToolTipText(System.getProperty("os.name").startsWith("Mac") ? "⌘ Entrée" : "Ctrl+Entrée");
        convert.putClientProperty("JButton.buttonType", "default");
        copy.addActionListener(e -> { Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(output.getText()), null); status.setText("Résultat copié."); });
        reuse.setToolTipText("Place le résultat dans l'éditeur du haut et inverse le sens");
        reuse.addActionListener(e -> reuse());

        JPanel bar = new JPanel(new BorderLayout()), sides = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0)), actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        sides.add(toSql);
        sides.add(toHql);
        actions.add(convert);
        bar.add(sides, BorderLayout.WEST);
        bar.add(actions, BorderLayout.EAST);

        JPanel options = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 8));
        options.add(new JLabel("Tenant"));
        options.add(tenant);
        options.add(new JLabel("Limite"));
        options.add(limit);
        options.add(new JLabel("Décalage"));
        options.add(offset);
        JTable filterTable = table(filters);
        filterTable.getColumnModel().getColumn(0).setMaxWidth(60);
        context.addTab("Paramètres", new JScrollPane(table(params)));
        context.addTab("Filtres Hibernate", new JScrollPane(filterTable));
        context.addTab("Options", options);
        context.setPreferredSize(new Dimension(200, 150));
        context.setMinimumSize(new Dimension(100, 90));

        JPanel source = new JPanel(new BorderLayout(0, 4));
        source.add(inputTitle, BorderLayout.NORTH);
        source.add(new RTextScrollPane(input));
        JSplitPane upper = new JSplitPane(JSplitPane.VERTICAL_SPLIT, source, context);
        upper.setResizeWeight(0.6);
        upper.setBorder(null);

        JPanel head = new JPanel(new BorderLayout()), tools = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        tools.add(reuse);
        tools.add(copy);
        head.add(outputTitle, BorderLayout.WEST);
        head.add(tools, BorderLayout.EAST);
        messages.setEditable(false);
        messages.setLineWrap(true);
        messages.setWrapStyleWord(true);
        messages.setMargin(new Insets(6, 8, 6, 8));
        JPanel result = new JPanel(new BorderLayout(0, 4));
        result.add(head, BorderLayout.NORTH);
        result.add(new RTextScrollPane(output));
        result.add(new JScrollPane(messages), BorderLayout.SOUTH);

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, upper, result);
        split.setResizeWeight(0.5);
        split.setBorder(null);
        JPanel p = new JPanel(new BorderLayout(0, 8));
        p.setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 0));
        p.add(bar, BorderLayout.NORTH);
        p.add(split);
        return p;
    }

    private static JLabel title(String s) {
        JLabel l = new JLabel(s);
        l.putClientProperty("FlatLaf.styleClass", "h4");
        return l;
    }

    private static RSyntaxTextArea editor(boolean editable) {
        RSyntaxTextArea a = new RSyntaxTextArea();
        try { Theme.load(MainWindow.class.getResourceAsStream("/org/fife/ui/rsyntaxtextarea/themes/" + (FlatLaf.isLafDark() ? "dark" : "idea") + ".xml")).apply(a); } catch (Exception ignored) { }
        a.setSyntaxEditingStyle(SyntaxConstants.SYNTAX_STYLE_SQL);
        a.setEditable(editable);
        a.setHighlightCurrentLine(false);
        a.setLineWrap(true);
        a.setWrapStyleWord(true);
        a.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        return a;
    }

    private static DefaultTableModel model(int editable, String... columns) {
        return new DefaultTableModel(columns, 0) {
            @Override public boolean isCellEditable(int r, int c) { return c == editable || c == 0 && editable == 2; }
            @Override public Class<?> getColumnClass(int c) { return editable == 2 && c == 0 ? Boolean.class : String.class; }
        };
    }

    private JTable table(DefaultTableModel m) {
        JTable t = new JTable(m);
        t.setRowHeight(26);
        t.setShowHorizontalLines(true);
        t.putClientProperty("terminateEditOnFocusLost", true);
        return t;
    }

    // ---- actions --------------------------------------------------------------------------

    private void browse() {
        JFileChooser c = new JFileChooser(path.getEditor().getItem().toString());
        c.setDialogTitle("Dossier du projet, ou JAR/WAR");
        c.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
        if (c.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) { path.setSelectedItem(c.getSelectedFile().getPath()); load(); }
    }

    private interface Task<T> { T run() throws Exception; }

    /** Runs away from the UI thread and reports the failure in the message area. */
    private <T> void background(String label, Task<T> task, java.util.function.Consumer<T> done) {
        load.setEnabled(false);
        convert.setEnabled(false);
        status.setText(label);
        new SwingWorker<T, Void>() {
            @Override protected T doInBackground() throws Exception { return task.run(); }
            @Override protected void done() {
                load.setEnabled(true);
                convert.setEnabled(project != null);
                try { done.accept(get()); }
                catch (Exception e) {
                    Throwable c = e.getCause() == null ? e : e.getCause();
                    output.setText("");
                    status.setText("Échec");
                    message(c.getMessage() == null ? c.toString() : c.getMessage(), true);
                }
            }
        }.execute();
    }

    void load() {
        String p = path.getEditor().getItem().toString().trim();
        if (p.isEmpty()) { browse(); return; }
        String base = db.getSelectedIndex() == 0 ? null : (String) db.getSelectedItem();
        String home = jdk.getText().trim();
        Project.Options o = new Project.Options(Path.of(p), base, home.isEmpty() ? null : Path.of(home), compile.isSelected(), Map.of());
        Project old = project;
        project = null;
        message("", false);
        background("Chargement du projet…", () -> {
            if (old != null) old.close();
            return Project.load(o, s -> SwingUtilities.invokeLater(() -> status.setText(s)));
        }, loaded -> {
            project = loaded;
            remember(p, home);
            enableConversion(true);
            status.setText("Hibernate " + loaded.version() + " · " + loaded.db() + " · " + loaded.entities().size() + " entités · " + loaded.queries().size() + " requêtes");
            message(String.join("\n", loaded.warnings()), false);
            filterQueries();
            showEntities();
            filters.setRowCount(0);
            for (Map<String, Object> f : loaded.filters()) {
                Map<?, ?> types = (Map<?, ?>) f.get("params");
                if (types.isEmpty()) filters.addRow(new Object[]{false, f.get("name"), "", "sans paramètre"});
                types.forEach((k, t) -> filters.addRow(new Object[]{false, f.get("name") + "." + k, "", t}));
            }
            context.setTitleAt(1, "Filtres Hibernate" + (filters.getRowCount() == 0 ? "" : " (" + filters.getRowCount() + ")"));
        });
    }

    private void remember(String p, String home) {
        LinkedHashSet<String> recent = new LinkedHashSet<>(List.of(p));
        for (int i = 0; i < path.getItemCount() && recent.size() < 8; i++) recent.add(path.getItemAt(i));
        prefs.put("recent", String.join("\n", recent));
        prefs.put("jdk", home);
        path.setModel(new DefaultComboBoxModel<>(recent.toArray(new String[0])));
    }

    private void enableConversion(boolean on) {
        convert.setEnabled(on);
        copy.setEnabled(on);
        reuse.setEnabled(on);
    }

    private void filterQueries() {
        queries.clear();
        if (project == null) return;
        String s = search.getText().toLowerCase(Locale.ROOT);
        for (Map<String, Object> q : project.queries()) if ((q.get("label") + " " + q.get("query")).toLowerCase(Locale.ROOT).contains(s)) queries.addElement(q);
    }

    private void showEntities() {
        DefaultMutableTreeNode root = new DefaultMutableTreeNode("Entités");
        for (Map<String, Object> e : project.entities()) {
            DefaultMutableTreeNode n = new DefaultMutableTreeNode(e.get("name") + "  ·  " + e.get("table"));
            for (Object o : (List<?>) e.get("props")) {
                Map<?, ?> p = (Map<?, ?>) o;
                String type = Objects.toString(p.get("target") != null ? p.get("target") : p.get("type"), "");
                n.add(new DefaultMutableTreeNode(p.get("path") + " : " + type.substring(type.lastIndexOf('.') + 1) + "  ·  " + String.join(", ", ((List<?>) p.get("columns")).stream().map(String::valueOf).toList())));
            }
            for (Object o : (List<?>) e.get("collections")) { Map<?, ?> c = (Map<?, ?>) o; n.add(new DefaultMutableTreeNode(c.get("path") + " [ ]  ·  " + c.get("table"))); }
            root.add(n);
        }
        entities.setModel(new DefaultTreeModel(root));
    }

    private void open(Map<String, Object> q) {
        boolean sql = Boolean.TRUE.equals(q.get("native"));
        (sql ? toHql : toSql).setSelected(true);
        direction();
        entity = (String) q.get("entity");
        input.setText(q.get("query").toString());
        input.setCaretPosition(0);
        convert();
    }

    private void direction() {
        boolean sql = toSql.isSelected();
        inputTitle.setText(sql ? "HQL / JPQL" : "SQL");
        outputTitle.setText(sql ? "SQL" : "HQL");
        params.setRowCount(0);
        context.setVisible(sql);
        if (context.getParent() instanceof JSplitPane s) s.resetToPreferredSizes();
    }

    private void reuse() {
        String text = output.getText();
        if (text.isBlank()) return;
        (toSql.isSelected() ? toHql : toSql).setSelected(true);
        entity = null;
        direction();
        input.setText(text);
        convert();
    }

    private void convert() {
        String text = input.getText();
        if (project == null || text.isBlank() || !convert.isEnabled()) return;
        Project p = project;
        if (toHql.isSelected()) {
            background("Conversion…", () -> p.toHql(text), b -> {
                show(b.hql());
                String notes = b.notes().isEmpty() ? "" : "• " + String.join("\n• ", b.notes()) + "\n\n";
                status.setText(b.error() == null ? "HQL vérifié par Hibernate " + p.version() : "HQL refusé par Hibernate, à ajuster");
                message(notes + (b.error() == null ? "SQL régénéré depuis ce HQL, à comparer avec l'original :\n" + Format.sql(b.check()) : b.error()), b.error() != null);
            });
            return;
        }
        Project.Request r;
        try { r = new Project.Request(text, entity, values(), activeFilters(), tenant.getText().trim(), number(limit), number(offset)); }
        catch (NumberFormatException e) { message("Limite et décalage doivent être des nombres entiers.", true); return; }
        background("Conversion…", () -> p.toSql(r), a -> {
            show(String.join("\n\n", ((List<?>) a.get("sql")).stream().map(s -> Format.sql(s.toString()) + ";").toList()));
            Map<String, String> before = values();
            params.setRowCount(0);
            int empty = 0;
            for (Object o : (List<?>) a.get("params")) {
                Map<?, ?> q = (Map<?, ?>) o;
                String v = before.getOrDefault(q.get("name"), "");
                if (v.isBlank()) empty++;
                Object hint = q.get("values") == null ? q.get("type") : q.get("type") + " : " + String.join(", ", ((List<?>) q.get("values")).stream().map(String::valueOf).toList());
                params.addRow(new Object[]{q.get("name"), v, hint + (Boolean.TRUE.equals(q.get("list")) ? "  (liste a, b, c)" : "")});
            }
            context.setTitleAt(0, "Paramètres" + (params.getRowCount() == 0 ? "" : " (" + params.getRowCount() + ")"));
            status.setText("Converti avec Hibernate " + p.version() + " pour " + p.db());
            List<String> lines = new ArrayList<>(((List<?>) a.get("warnings")).stream().map(String::valueOf).toList());
            if (empty > 0) lines.add("Renseigne les paramètres puis reconvertis pour obtenir un SQL exécutable.");
            message(String.join("\n", lines), false);
        });
    }

    private void show(String text) { output.setText(text); output.setCaretPosition(0); }

    private void message(String text, boolean error) {
        messages.setForeground(error ? UIManager.getColor("Actions.Red") : UIManager.getColor("TextArea.foreground"));
        messages.setText(text);
        messages.setCaretPosition(0);
    }

    private static Integer number(JTextField f) { return f.getText().isBlank() ? null : Integer.valueOf(f.getText().trim()); }

    private Map<String, String> values() {
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < params.getRowCount(); i++) out.put(params.getValueAt(i, 0).toString(), Objects.toString(params.getValueAt(i, 1), ""));
        return out;
    }

    private Map<String, Map<String, String>> activeFilters() {
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        for (int i = 0; i < filters.getRowCount(); i++) {
            if (!Boolean.TRUE.equals(filters.getValueAt(i, 0))) continue;
            String name = filters.getValueAt(i, 1).toString();
            int dot = name.lastIndexOf('.');
            boolean plain = "sans paramètre".equals(filters.getValueAt(i, 3));
            Map<String, String> v = out.computeIfAbsent(plain ? name : name.substring(0, dot), k -> new LinkedHashMap<>());
            if (!plain) v.put(name.substring(dot + 1), Objects.toString(filters.getValueAt(i, 2), ""));
        }
        return out;
    }

    private record Listener(Runnable action) implements DocumentListener {
        public void insertUpdate(DocumentEvent e) { action.run(); }
        public void removeUpdate(DocumentEvent e) { action.run(); }
        public void changedUpdate(DocumentEvent e) { action.run(); }
    }

    // Used by the UI smoke test.
    void openProject(String p) { path.setSelectedItem(p); load(); }
    void selectQuery(int i) { queryList.setSelectedIndex(i); }
    void setParam(int row, String v) { params.setValueAt(v, row, 1); convert(); }
    boolean idle() { return load.isEnabled(); }
    String result() { return output.getText(); }
}
