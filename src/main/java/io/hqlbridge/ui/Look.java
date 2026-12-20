package io.hqlbridge.ui;

import com.formdev.flatlaf.*;
import com.formdev.flatlaf.fonts.inter.FlatInterFont;
import com.formdev.flatlaf.fonts.jetbrains_mono.FlatJetBrainsMonoFont;
import java.awt.*;
import java.awt.geom.*;
import java.util.Map;
import java.util.prefs.Preferences;
import javax.swing.*;
import org.fife.ui.rsyntaxtextarea.*;
import org.fife.ui.rtextarea.RTextScrollPane;

/** Themes, fonts, icons and the few painted components that give the window its style. */
final class Look {
    private static final Preferences PREFS = Preferences.userNodeForPackage(Look.class);

    private Look() {}

    static void install() {
        FlatInterFont.install();
        FlatJetBrainsMonoFont.install();
        FlatLaf.registerCustomDefaultsSource("io.hqlbridge.ui.theme");
        UIManager.put("defaultFont", new Font(FlatInterFont.FAMILY, Font.PLAIN, 13));
        String saved = PREFS.get("theme", "");
        use(saved.isEmpty() ? systemIsDark() : saved.equals("dark"));
    }

    static void use(boolean dark) {
        if (dark) FlatDarkLaf.setup(); else FlatLightLaf.setup();
    }

    static void toggle() {
        boolean dark = !FlatLaf.isLafDark();
        PREFS.put("theme", dark ? "dark" : "light");
        use(dark);
        FlatLaf.updateUI();
    }

    private static boolean systemIsDark() {
        try {
            String[] cmd = System.getProperty("os.name").startsWith("Mac") ? new String[]{"defaults", "read", "-g", "AppleInterfaceStyle"}
                    : new String[]{"reg", "query", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", "/v", "AppsUseLightTheme"};
            String s = new String(new ProcessBuilder(cmd).redirectErrorStream(true).start().getInputStream().readAllBytes());
            return s.trim().equals("Dark") || s.contains("0x0");
        } catch (Exception e) { return false; }
    }

    static Color color(String key) { return UIManager.getColor("hb." + key); }

    static Font font(int style, float size) { return UIManager.getFont("defaultFont").deriveFont(style, size); }

    static Font mono(int size) { return new Font(FlatJetBrainsMonoFont.FAMILY, Font.PLAIN, size); }

    /** Text whose color follows the theme. */
    static JLabel label(String text, String color, int style, float size) {
        return new JLabel(text) {
            @Override public void updateUI() { super.updateUI(); setFont(font(style, size)); setForeground(color(color)); }
        };
    }

    static void editor(RSyntaxTextArea a, RTextScrollPane scroll) {
        Font mono = new Font(FlatJetBrainsMonoFont.FAMILY, Font.PLAIN, 13);
        SyntaxScheme s = new SyntaxScheme(mono, false);
        Color text = UIManager.getColor("TextArea.foreground");
        for (Style x : s.getStyles()) if (x != null) { x.foreground = text; x.background = null; x.font = mono; x.underline = false; }
        Map.of(TokenTypes.RESERVED_WORD, "keyword", TokenTypes.RESERVED_WORD_2, "keyword", TokenTypes.DATA_TYPE, "keyword", TokenTypes.FUNCTION, "function",
                TokenTypes.LITERAL_CHAR, "string", TokenTypes.LITERAL_STRING_DOUBLE_QUOTE, "string", TokenTypes.LITERAL_NUMBER_DECIMAL_INT, "number", TokenTypes.LITERAL_NUMBER_FLOAT, "number",
                TokenTypes.COMMENT_EOL, "comment", TokenTypes.COMMENT_MULTILINE, "comment").forEach((t, c) -> s.getStyle(t).foreground = color("editor." + c));
        a.setSyntaxScheme(s);
        a.setFont(mono);
        a.setBackground(color("surface"));
        a.setForeground(text);
        a.setCaretColor(color("accent"));
        a.setSelectionColor(color("editor.selection"));
        a.setMatchedBracketBGColor(color("editor.selection"));
        a.setMatchedBracketBorderColor(null);
        a.setMargin(new Insets(8, 8, 8, 8));
        scroll.getGutter().setBackground(color("surface"));
        scroll.getGutter().setBorderColor(color("surface"));
        scroll.getGutter().setLineNumberColor(color("muted"));
        scroll.getGutter().setLineNumberFont(mono.deriveFont(11f));
    }

    /** Rounded surface with a hairline border. */
    static final class Card extends JPanel {
        Card(LayoutManager l) { super(l); setOpaque(false); setBorder(BorderFactory.createEmptyBorder(1, 1, 1, 1)); }

        @Override protected void paintComponent(Graphics g) { fill(g, color("surface"), 14); }

        @Override protected void paintChildren(Graphics g) {
            super.paintChildren(g);
            Graphics2D g2 = smooth(g);
            // Square children would cover the corners: put the page color back, then draw the outline.
            Area corners = new Area(new Rectangle(0, 0, getWidth(), getHeight()));
            corners.subtract(new Area(new RoundRectangle2D.Double(0, 0, getWidth(), getHeight(), 14, 14)));
            g2.setColor(UIManager.getColor("Panel.background"));
            g2.fill(corners);
            g2.setColor(color("line"));
            g2.draw(new RoundRectangle2D.Double(0.5, 0.5, getWidth() - 1, getHeight() - 1, 14, 14));
            g2.dispose();
        }

        private void fill(Graphics g, Color c, int arc) {
            Graphics2D g2 = smooth(g);
            g2.setColor(c);
            g2.fillRoundRect(0, 0, getWidth(), getHeight(), arc, arc);
            g2.dispose();
        }
    }

    /** Two-way switch. */
    static final class Segment extends JToggleButton {
        Segment(String text) {
            super(text);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        }

        @Override public Dimension getPreferredSize() { Dimension d = super.getPreferredSize(); return new Dimension(d.width + 12, 32); }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = smooth(g);
            if (isSelected() || getModel().isRollover()) {
                g2.setColor(color(isSelected() ? "selected" : "hover"));
                g2.fillRoundRect(0, 0, getWidth(), getHeight(), 10, 10);
            }
            if (isFocusOwner()) { g2.setColor(color("accent")); g2.drawRoundRect(1, 1, getWidth() - 3, getHeight() - 3, 9, 9); }
            g2.setFont(font(isSelected() ? Font.BOLD : Font.PLAIN, 13));
            g2.setColor(isSelected() ? UIManager.getColor("Label.foreground") : color("muted"));
            FontMetrics m = g2.getFontMetrics();
            g2.drawString(getText(), (getWidth() - m.stringWidth(getText())) / 2, (getHeight() - m.getHeight()) / 2 + m.getAscent());
            g2.dispose();
        }
    }

    static Graphics2D smooth(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        return g2;
    }

    /** Line icons drawn on a 16-unit grid, in the color of their button. */
    enum Glyph implements Icon {
        THEME, SETTINGS, FOLDER, COPY, SWAP;

        @Override public int getIconWidth() { return 16; }
        @Override public int getIconHeight() { return 16; }

        @Override public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = smooth(g);
            g2.translate(x, y);
            g2.setColor(c.isEnabled() ? UIManager.getColor("Label.foreground") : UIManager.getColor("Label.disabledForeground"));
            g2.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            switch (this) {
                case THEME -> {
                    if (FlatLaf.isLafDark()) {
                        g2.draw(new Ellipse2D.Double(5, 5, 6, 6));
                        for (int i = 0; i < 8; i++) { double a = i * Math.PI / 4; g2.draw(new Line2D.Double(8 + 5 * Math.cos(a), 8 + 5 * Math.sin(a), 8 + 6.6 * Math.cos(a), 8 + 6.6 * Math.sin(a))); }
                    } else {
                        Area moon = new Area(new Ellipse2D.Double(2, 2, 12, 12));
                        moon.subtract(new Area(new Ellipse2D.Double(6.5, 0, 11, 11)));
                        g2.draw(moon);
                    }
                }
                case SETTINGS -> {
                    for (double[] r : new double[][]{{4, 10.5}, {8, 5}, {12, 9}}) {
                        g2.draw(new Line2D.Double(1.5, r[0], r[1] - 1.8, r[0]));
                        g2.draw(new Line2D.Double(r[1] + 1.8, r[0], 14.5, r[0]));
                        g2.draw(new Ellipse2D.Double(r[1] - 1.8, r[0] - 1.8, 3.6, 3.6));
                    }
                }
                case FOLDER -> path(g2, true, 1.5, 12.8, 1.5, 3.5, 6, 3.5, 7.6, 5.2, 14.5, 5.2, 14.5, 12.8);
                case COPY -> { g2.draw(new RoundRectangle2D.Double(5.5, 5.5, 8.5, 8.5, 2.5, 2.5)); path(g2, false, 3.5, 10.5, 2, 10.5, 2, 2, 10.5, 2, 10.5, 3.5); }
                case SWAP -> { path(g2, false, 2, 5.5, 14, 5.5); path(g2, false, 11, 2.5, 14, 5.5); path(g2, false, 14, 10.5, 2, 10.5); path(g2, false, 5, 13.5, 2, 10.5); }
            }
            g2.dispose();
        }

        private static void path(Graphics2D g, boolean close, double... p) {
            Path2D s = new Path2D.Double();
            s.moveTo(p[0], p[1]);
            for (int i = 2; i < p.length; i += 2) s.lineTo(p[i], p[i + 1]);
            if (close) s.closePath();
            g.draw(s);
        }
    }

    /** App icon: an arch carrying a query from one bank to the other. */
    static java.awt.image.BufferedImage appIcon(int size) {
        var img = new java.awt.image.BufferedImage(size, size, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = smooth(img.createGraphics());
        g.scale(size / 100.0, size / 100.0);
        g.setColor(new Color(0x0E5A4F));
        g.fill(new RoundRectangle2D.Double(8, 8, 84, 84, 40, 40));
        g.setStroke(new BasicStroke(7, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(new Color(0x7FE3CF));
        g.draw(new Arc2D.Double(28, 34, 44, 52, 0, 180, Arc2D.OPEN));
        g.setColor(new Color(0xE4EAF0));
        g.draw(new Line2D.Double(22, 64, 78, 64));
        g.setColor(new Color(0xF2B27A));
        g.fill(new Ellipse2D.Double(43.5, 27.5, 13, 13));
        g.dispose();
        return img;
    }
}
