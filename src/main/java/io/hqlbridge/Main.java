package io.hqlbridge;

import io.hqlbridge.cli.Cli;
import io.hqlbridge.ui.MainWindow;

public final class Main {
    public static void main(String[] args) {
        if (args.length == 0) MainWindow.launch();
        else System.exit(new Cli(System.out, System.err).run(args));
    }
}
