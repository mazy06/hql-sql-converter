package io.hqlsqlconverter.ui;

import com.formdev.flatlaf.FlatLaf;
import io.hqlsqlconverter.project.Project;
import io.hqlsqlconverter.sql.Format;
import io.hqlsqlconverter.ui.Look.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.*;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.prefs.Preferences;
import javax.swing.*;
import javax.swing.event.*;
import javax.swing.table.*;
import javax.swing.tree.*;
import org.fife.ui.rsyntaxtextarea.*;
import org.fife.ui.rtextarea.RTextScrollPane;

/** Main window: project on top, queries and entities on the left, source and result side by side. */
public final class MainWindow extends JFrame {
    private static final String[] DATABASES = {"Détectée", "postgresql", "mysql", "mariadb", "oracle", "sqlserver", "h2"};
    private static final boolean MAC = System.getProperty("os.name").startsWith("Mac");

    private final Preferences prefs = Preferences.userNodeForPackage(MainWindow.class);
    private final JComboBox<String> path = new JComboBox<>();
    private final JComboBox<String> db = new JComboBox<>(DATABASES);
    private final JTextField jdk = new JTextField(18);
    private final JCheckBox compile = new JCheckBox("Compiler avant de charger", true);
    private final JButton load = new JButton("Charger"), convert = new JButton("Convertir"), copy = new JButton("Copier", Glyph.COPY), reuse = new JButton("Inverser", Glyph.SWAP);
    private final Segment toSql = new Segment("HQL → SQL"), toHql = new Segment("SQL → HQL");
    private final RSyntaxTextArea input = editor(true), output = editor(false);
    private final RTextScrollPane inputScroll = new RTextScrollPane(input), outputScroll = new RTextScrollPane(output);
    private final JLabel inputTitle = Look.label("HQL", "muted", Font.BOLD, 12), outputTitle = Look.label("SQL", "muted", Font.BOLD, 12);
    private final JLabel status = Look.label("Choisis un projet Maven ou Gradle, ou un JAR/WAR.", "muted", Font.PLAIN, 12);
    private final JTextArea messages = new JTextArea();
    private final JTextField search = new JTextField(), tenant = new JTextField(8), limit = new JTextField(5), offset = new JTextField(5);
    private final DefaultListModel<Map<String, Object>> queries = new DefaultListModel<>();
    private final JList<Map<String, Object>> queryList = new JList<>(queries);
    private final JTree entities = new JTree(new DefaultMutableTreeNode("Aucun projet"));
    private final DefaultTableModel params = model(1, "Paramètre", "Valeur", "Type"), filters = model(2, "Actif", "Filtre", "Valeur", "Type");
    private final JTabbedPane context = new JTabbedPane();
    private final JSplitPane sourceSplit = split(JSplitPane.VERTICAL_SPLIT);
    private final JSplitPane resultSplit = split(JSplitPane.VERTICAL_SPLIT);
    private final Card contextCard = new Card(new BorderLayout());
    private final JPanel messageCard = new JPanel(new BorderLayout());

    private Project project;
    private String entity;
    private String tone = "muted";

    public static void launch() {
        System.setProperty("apple.awt.application.name", "HQL SQL Converter");
        SwingUtilities.invokeLater(() -> {
            Look.install();
            new MainWindow().setVisible(true);
        });
    }

    MainWindow() {
        super("HQL SQL Converter");
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setIconImages(List.of(Look.appIcon(16), Look.appIcon(32), Look.appIcon(64), Look.appIcon(256)));
        if (MAC) {
            // The header takes the place of the title bar; the system buttons stay.
            getRootPane().putClientProperty("apple.awt.fullWindowContent", true);
            getRootPane().putClientProperty("apple.awt.transparentTitleBar", true);
            getRootPane().putClientProperty("apple.awt.windowTitleVisible", false);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { if (project != null) project.close(); }));
        JPanel root = new JPanel(new BorderLayout(0, 12));
        root.setBorder(BorderFactory.createEmptyBorder(MAC ? 12 : 14, 16, 10, 16));
        root.add(header(), BorderLayout.NORTH);
        JSplitPane split = split(JSplitPane.HORIZONTAL_SPLIT);
        split.setLeftComponent(sidebar());
        split.setRightComponent(workspace());
        split.setDividerLocation(290);
        root.add(split);
        root.add(status, BorderLayout.SOUTH);
        setContentPane(root);
        setSize(1380, 860);
        setMinimumSize(new Dimension(1040, 620));
        setLocationRelativeTo(null);

        getRootPane().registerKeyboardAction(e -> convert(), KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx()), JComponent.WHEN_IN_FOCUSED_WINDOW);
        toSql.setSelected(true);
        restyle();
        direction();
        enableConversion(false);
        messages.setText("Les avertissements et la vérification du HQL s'affichent ici.");
    }

    // ---- layout ---------------------------------------------------------------------------

    private JComponent header() {
        path.setEditable(true);
        path.setPrototypeDisplayValue("x".repeat(30));
        for (String p : prefs.get("recent", "").split("\n")) if (!p.isBlank()) path.addItem(p);
        ((JTextField) path.getEditor().getEditorComponent()).putClientProperty("JTextField.placeholderText", "Dossier du projet, JAR ou WAR");
        JButton browse = new JButton("Parcourir", Glyph.FOLDER);
        browse.addActionListener(e -> browse());
        load.addActionListener(e -> load());
        JButton settings = round(Glyph.SETTINGS, "Base, JDK et compilation"), theme = round(Glyph.THEME, "Passer du thème clair au thème sombre");
        settings.addActionListener(e -> settings(settings));
        theme.addActionListener(e -> { Look.toggle(); restyle(); });

        JLabel name = new JLabel("HQL SQL Converter", new ImageIcon(Look.appIcon(48).getScaledInstance(24, 24, Image.SCALE_SMOOTH)), SwingConstants.LEADING) {
            @Override public void updateUI() { super.updateUI(); setFont(Look.font(Font.BOLD, 15)); }
        };
        name.setIconTextGap(8);
        name.setBorder(BorderFactory.createEmptyBorder(0, MAC ? 70 : 0, 0, 16));
        JPanel right = row(FlowLayout.RIGHT, browse, load, settings, theme), p = new JPanel(new BorderLayout(8, 0));
        p.add(name, BorderLayout.WEST);
        p.add(path);
        p.add(right, BorderLayout.EAST);
        return p;
    }

    private void settings(JComponent anchor) {
        JPopupMenu menu = new JPopupMenu();
        JPanel p = new JPanel(new GridBagLayout());
        p.setOpaque(false);
        p.setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));
        jdk.setText(jdk.getText().isBlank() ? prefs.get("jdk", "") : jdk.getText());
        jdk.putClientProperty("JTextField.placeholderText", "Java de l'application");
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(5, 4, 5, 4);
        c.anchor = GridBagConstraints.WEST;
        c.fill = GridBagConstraints.HORIZONTAL;
        JComponent[][] rows = {{new JLabel("Base visée"), db}, {new JLabel("JDK du projet"), jdk}, {new JLabel(), compile}};
        for (c.gridy = 0; c.gridy < rows.length; c.gridy++) for (c.gridx = 0; c.gridx < 2; c.gridx++) p.add(rows[c.gridy][c.gridx], c);
        JLabel hint = Look.label("Pris en compte au prochain chargement.", "muted", Font.PLAIN, 12);
        c.gridx = 0;
        c.gridwidth = 2;
        p.add(hint, c);
        menu.add(p);
        SwingUtilities.updateComponentTreeUI(menu);
        menu.show(anchor, anchor.getWidth() - menu.getPreferredSize().width, anchor.getHeight() + 6);
    }

    private JComponent sidebar() {
        search.putClientProperty("JTextField.placeholderText", "Rechercher une requête");
        search.putClientProperty("JTextField.showClearButton", true);
        search.getDocument().addDocumentListener(new Listener(this::filterQueries));
        queryList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        queryList.setFixedCellHeight(50);
        queryList.setCellRenderer(new QueryRow());
        queryList.addListSelectionListener(e -> { if (!e.getValueIsAdjusting() && queryList.getSelectedValue() != null) open(queryList.getSelectedValue()); });
        entities.setRootVisible(false);
        entities.setShowsRootHandles(true);
        entities.setCellRenderer(new DefaultTreeCellRenderer() {
            @Override public Component getTreeCellRendererComponent(JTree t, Object v, boolean sel, boolean open, boolean leaf, int row, boolean focus) {
                super.getTreeCellRendererComponent(t, v, sel, open, leaf, row, focus);
                setIcon(null);
                return this;
            }
        });
        JPanel list = new JPanel(new BorderLayout(0, 8)), top = new JPanel(new BorderLayout());
        list.setOpaque(false);
        top.setOpaque(false);
        top.setBorder(BorderFactory.createEmptyBorder(10, 10, 0, 10));
        top.add(search);
        list.add(top, BorderLayout.NORTH);
        list.add(scroll(queryList));
        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Requêtes", list);
        tabs.addTab("Entités", scroll(entities));
        Card card = new Card(new BorderLayout());
        card.add(tabs);
        return card;
    }

    /** One query: method name first, where it lives underneath, its language on the right. */
    private static final class QueryRow extends JPanel implements ListCellRenderer<Map<String, Object>> {
        private final JLabel name = new JLabel(), place = new JLabel(), kind = new JLabel();
        private boolean selected;

        QueryRow() {
            super(new BorderLayout(8, 0));
            setOpaque(false);
            setBorder(BorderFactory.createEmptyBorder(6, 16, 6, 16));
            JPanel text = new JPanel(new GridLayout(2, 1));
            text.setOpaque(false);
            text.add(name);
            text.add(place);
            add(text);
            add(kind, BorderLayout.EAST);
        }

        @Override public Component getListCellRendererComponent(JList<? extends Map<String, Object>> l, Map<String, Object> q, int i, boolean sel, boolean focus) {
            String label = q.get("label").toString();
            int cut = label.indexOf(label.contains(" « ") ? " « " : ".");
            selected = sel;
            name.setText(cut < 0 ? label : label.substring(cut + 1).replaceAll("^« | »$", ""));
            place.setText(cut < 0 ? "" : label.substring(0, cut));
            kind.setText(Boolean.TRUE.equals(q.get("native")) ? "SQL" : "HQL");
            name.setFont(Look.font(Font.PLAIN, 13));
            name.setForeground(UIManager.getColor("Label.foreground"));
            place.setFont(Look.font(Font.PLAIN, 11));
            place.setForeground(Look.color("muted"));
            kind.setFont(Look.font(Font.BOLD, 10));
            kind.setForeground(Look.color(Boolean.TRUE.equals(q.get("native")) ? "editor.keyword" : "accent"));
            setToolTipText(label);
            return this;
        }

        @Override protected void paintComponent(Graphics g) {
            if (!selected) return;
            Graphics2D g2 = Look.smooth(g);
            g2.setColor(Look.color("selected"));
            g2.fillRoundRect(6, 2, getWidth() - 12, getHeight() - 4, 10, 10);
            g2.dispose();
        }
    }

    private JComponent workspace() {
        ButtonGroup g = new ButtonGroup();
        g.add(toSql);
        g.add(toHql);
        toSql.addActionListener(e -> { entity = null; direction(); });
        toHql.addActionListener(e -> { entity = null; direction(); });
        convert.addActionListener(e -> convert());
        convert.setToolTipText(MAC ? "⌘ Entrée" : "Ctrl+Entrée");
        primary(load, true);
        copy.addActionListener(e -> { Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(output.getText()), null); status("Résultat copié.", "ok"); });
        reuse.setToolTipText("Convertit le résultat dans l'autre sens");
        reuse.addActionListener(e -> reuse());
        for (JButton b : List.of(copy, reuse)) b.putClientProperty("JButton.buttonType", "toolBarButton");

        Card switcher = new Card(new FlowLayout(FlowLayout.LEFT, 3, 2));
        switcher.add(toSql);
        switcher.add(toHql);
        JPanel bar = new JPanel(new BorderLayout());
        bar.add(switcher, BorderLayout.WEST);
        bar.add(row(FlowLayout.RIGHT, convert), BorderLayout.EAST);

        JPanel options = row(FlowLayout.LEFT, new JLabel("Tenant"), tenant, new JLabel("Limite"), limit, new JLabel("Décalage"), offset);
        options.setBorder(BorderFactory.createEmptyBorder(8, 4, 8, 4));
        JTable filterTable = table(filters);
        filterTable.getColumnModel().getColumn(0).setMaxWidth(60);
        context.addTab("Paramètres", scroll(table(params)));
        context.addTab("Filtres", scroll(filterTable));
        context.addTab("Options", options);
        contextCard.add(context);

        messages.setEditable(false);
        messages.setLineWrap(true);
        messages.setWrapStyleWord(true);
        messages.setMargin(new Insets(2, 14, 10, 14));
        messageCard.add(pane(Look.label("Vérification", "muted", Font.BOLD, 12), scroll(messages)));

        sourceSplit.setTopComponent(pane(inputTitle, inputScroll));
        sourceSplit.setBottomComponent(contextCard);
        sourceSplit.setResizeWeight(0.6);
        resultSplit.setTopComponent(pane(outputTitle, outputScroll, reuse, copy));
        resultSplit.setBottomComponent(messageCard);
        resultSplit.setResizeWeight(0.6);
        for (Component c : List.of(contextCard, messageCard)) { c.setPreferredSize(new Dimension(200, 250)); c.setMinimumSize(new Dimension(100, 110)); }
        JSplitPane sides = split(JSplitPane.HORIZONTAL_SPLIT);
        sides.setLeftComponent(sourceSplit);
        sides.setRightComponent(resultSplit);
        sides.setResizeWeight(0.5);
        JPanel p = new JPanel(new BorderLayout(0, 10));
        p.add(bar, BorderLayout.NORTH);
        p.add(sides);
        return p;
    }

    private static Card pane(JLabel title, JComponent content, JComponent... tools) {
        Card c = new Card(new BorderLayout());
        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        head.setBorder(BorderFactory.createEmptyBorder(4, 14, 4, 6));
        head.setPreferredSize(new Dimension(100, 42));
        head.add(title, BorderLayout.WEST);
        head.add(row(FlowLayout.RIGHT, tools), BorderLayout.EAST);
        c.add(head, BorderLayout.NORTH);
        c.add(content);
        return c;
    }

    private static JPanel row(int align, JComponent... items) {
        JPanel p = new JPanel(new FlowLayout(align, 8, 0));
        p.setOpaque(false);
        ((FlowLayout) p.getLayout()).setAlignOnBaseline(false);
        for (JComponent c : items) p.add(c);
        return p;
    }

    private static JButton round(Icon icon, String tip) {
        JButton b = new JButton(icon);
        b.setToolTipText(tip);
        b.getAccessibleContext().setAccessibleName(tip);
        b.setPreferredSize(new Dimension(34, 32));
        b.putClientProperty("JButton.buttonType", "toolBarButton");
        return b;
    }

    /** One accented button at a time: the next step. */
    private static void primary(JButton b, boolean on) {
        b.putClientProperty("FlatLaf.style", on ? "background: $Button.default.background; foreground: $Button.default.foreground; hoverBackground: $Button.default.hoverBackground; pressedBackground: $Button.default.pressedBackground; borderWidth: 0" : null);
    }

    private static JScrollPane scroll(JComponent c) {
        JScrollPane s = new JScrollPane(c);
        s.setBorder(BorderFactory.createEmptyBorder());
        return s;
    }

    private static JSplitPane split(int orientation) {
        JSplitPane s = new JSplitPane(orientation);
        s.setBorder(null);
        s.setContinuousLayout(true);
        return s;
    }

    /** Applies what Swing does not refresh by itself when the theme changes. */
    void restyle() {
        Look.editor(input, inputScroll);
        Look.editor(output, outputScroll);
        messages.setFont(Look.mono(12));
        messages.setBackground(Look.color("surface"));
        messages.setForeground(tone.equals("error") ? Look.color("error") : UIManager.getColor("TextArea.foreground"));
        if (MAC) getRootPane().putClientProperty("apple.awt.windowAppearance", FlatLaf.isLafDark() ? "NSAppearanceNameVibrantDark" : "NSAppearanceNameVibrantLight");
        repaint();
    }

    private static RSyntaxTextArea editor(boolean editable) {
        RSyntaxTextArea a = new RSyntaxTextArea();
        a.setSyntaxEditingStyle(SyntaxConstants.SYNTAX_STYLE_SQL);
        a.setEditable(editable);
        a.setHighlightCurrentLine(false);
        a.setLineWrap(true);
        a.setWrapStyleWord(true);
        return a;
    }

    private static DefaultTableModel model(int editable, String... columns) {
        return new DefaultTableModel(columns, 0) {
            @Override public boolean isCellEditable(int r, int c) { return c == editable || c == 0 && editable == 2; }
            @Override public Class<?> getColumnClass(int c) { return editable == 2 && c == 0 ? Boolean.class : String.class; }
        };
    }

    private static JTable table(DefaultTableModel m) {
        JTable t = new JTable(m);
        t.putClientProperty("terminateEditOnFocusLost", true);
        t.getTableHeader().setReorderingAllowed(false);
        ((JLabel) t.getTableHeader().getDefaultRenderer()).setHorizontalAlignment(SwingConstants.LEADING);
        int last = m.getColumnCount() - 1;
        t.getColumnModel().getColumn(last).setPreferredWidth(190);
        t.getColumnModel().getColumn(last).setCellRenderer(new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable x, Object v, boolean sel, boolean focus, int r, int c) {
                super.getTableCellRendererComponent(x, v, sel, false, r, c);
                setForeground(Look.color("muted"));
                setToolTipText(Objects.toString(v, null));
                return this;
            }
        });
        return t;
    }

    private void status(String text, String color) {
        status.setText(text);
        status.setForeground(Look.color(color));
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
        status(label, "muted");
        new SwingWorker<T, Void>() {
            @Override protected T doInBackground() throws Exception { return task.run(); }
            @Override protected void done() {
                load.setEnabled(true);
                convert.setEnabled(project != null);
                try { done.accept(get()); }
                catch (Exception e) {
                    Throwable c = e.getCause() == null ? e : e.getCause();
                    output.setText("");
                    status("Échec", "error");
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
            return Project.load(o, s -> SwingUtilities.invokeLater(() -> status(s, "muted")));
        }, loaded -> {
            project = loaded;
            remember(p, home);
            enableConversion(true);
            status("Hibernate " + loaded.version() + " · " + loaded.db() + " · " + loaded.entities().size() + " entités · " + loaded.queries().size() + " requêtes", "muted");
            message(String.join("\n", loaded.warnings()), false);
            filterQueries();
            showEntities();
            filters.setRowCount(0);
            for (Map<String, Object> f : loaded.filters()) {
                Map<?, ?> types = (Map<?, ?>) f.get("params");
                if (types.isEmpty()) filters.addRow(new Object[]{false, f.get("name"), "", "sans paramètre"});
                types.forEach((k, t) -> filters.addRow(new Object[]{false, f.get("name") + "." + k, "", t}));
            }
            context.setTitleAt(1, "Filtres" + (filters.getRowCount() == 0 ? "" : " (" + filters.getRowCount() + ")"));
        });
    }

    private void remember(String p, String home) {
        LinkedHashSet<String> recent = new LinkedHashSet<>(List.of(p));
        for (int i = 0; i < path.getItemCount() && recent.size() < 8; i++) recent.add(path.getItemAt(i));
        prefs.put("recent", String.join("\n", recent));
        prefs.put("jdk", home);
        path.setModel(new DefaultComboBoxModel<>(recent.toArray(new String[0])));
        JTextField field = (JTextField) path.getEditor().getEditorComponent();
        SwingUtilities.invokeLater(() -> field.setCaretPosition(field.getText().length()));
    }

    private void enableConversion(boolean on) {
        convert.setEnabled(on);
        copy.setEnabled(on);
        reuse.setEnabled(on);
        primary(load, !on);
        primary(convert, on);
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
        limit.setText(Objects.toString(q.get("limit"), ""));
        input.setText(q.get("query").toString());
        input.setCaretPosition(0);
        convert();
    }

    private void direction() {
        boolean sql = toSql.isSelected();
        inputTitle.setText(sql ? "HQL / JPQL" : "SQL");
        outputTitle.setText(sql ? "SQL" : "HQL");
        params.setRowCount(0);
        contextCard.setVisible(sql);
        sourceSplit.setDividerSize(sql ? 10 : 0);
        SwingUtilities.invokeLater(() -> { if (sql) sourceSplit.setDividerLocation(0.6); resultSplit.setDividerLocation(0.6); });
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
                status(b.error() == null ? "HQL vérifié par Hibernate " + p.version() : "HQL refusé par Hibernate, à ajuster", b.error() == null ? "ok" : "warn");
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
            status("Converti avec Hibernate " + p.version() + " pour " + p.db(), "muted");
            List<String> lines = new ArrayList<>(((List<?>) a.get("warnings")).stream().map(String::valueOf).toList());
            if (empty > 0) lines.add("Renseigne les paramètres puis reconvertis pour obtenir un SQL exécutable.");
            message(String.join("\n", lines), false);
        });
    }

    private void show(String text) { output.setText(text); output.setCaretPosition(0); }

    private void message(String text, boolean error) {
        tone = error ? "error" : "muted";
        messages.setForeground(error ? Look.color("error") : UIManager.getColor("TextArea.foreground"));
        messages.setText(text.isBlank() ? "Rien à signaler." : text);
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
