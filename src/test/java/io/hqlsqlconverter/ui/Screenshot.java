package io.hqlsqlconverter.ui;

import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;

/** Drives the real window on a sample project and saves what it draws. Args: project, output folder. */
public final class Screenshot {
    private static MainWindow w;

    public static void main(String[] a) {
        try { run(a); } catch (Exception e) { e.printStackTrace(); System.exit(1); }
    }

    private static void run(String[] a) throws Exception {
        SwingUtilities.invokeAndWait(() -> { System.setProperty("flatlaf.animation", "false"); Look.install(); Look.use(false); w = new MainWindow(); w.setVisible(true); w.openProject(a[0]); });
        settle();
        SwingUtilities.invokeAndWait(() -> w.selectQuery(0));
        settle();
        SwingUtilities.invokeAndWait(() -> w.setParam(0, "ACTIVE"));
        settle();
        SwingUtilities.invokeAndWait(() -> w.setParam(1, "1, 2, 3"));
        settle();
        save(a[1] + "/hql-vers-sql-clair.png");
        theme(true);
        save(a[1] + "/hql-vers-sql-sombre.png");
        System.out.println(w.result());
        SwingUtilities.invokeAndWait(() -> w.selectQuery(1));
        settle();
        save(a[1] + "/sql-vers-hql-sombre.png");
        theme(false);
        save(a[1] + "/sql-vers-hql-clair.png");
        System.out.println(w.result());
        java.util.prefs.Preferences.userNodeForPackage(MainWindow.class).removeNode();
        System.exit(0);
    }

    private static void theme(boolean dark) throws Exception { SwingUtilities.invokeAndWait(() -> { Look.use(dark); com.formdev.flatlaf.FlatLaf.updateUI(); w.restyle(); }); }

    private static void settle() throws Exception {
        boolean[] idle = {false};
        for (int i = 0; i < 3000 && !idle[0]; i++) { Thread.sleep(200); SwingUtilities.invokeAndWait(() -> idle[0] = w.idle()); }
        Thread.sleep(300);
    }

    private static void save(String file) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            BufferedImage i = new BufferedImage(w.getRootPane().getWidth(), w.getRootPane().getHeight(), BufferedImage.TYPE_INT_RGB);
            w.getRootPane().paint(i.getGraphics());
            try { ImageIO.write(i, "png", new File(file)); } catch (Exception e) { throw new RuntimeException(e); }
        });
    }
}
