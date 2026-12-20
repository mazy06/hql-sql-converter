package io.hqlsqlconverter.ui;

import java.io.File;
import javax.imageio.ImageIO;

/** Writes the app icon as PNG files. Args: output folder, then sizes. */
public final class IconFiles {
    public static void main(String[] a) throws Exception {
        for (int i = 1; i < a.length; i++) ImageIO.write(Look.appIcon(Integer.parseInt(a[i])), "png", new File(a[0], a[i] + ".png"));
    }
}
