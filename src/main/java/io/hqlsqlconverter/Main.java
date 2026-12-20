package io.hqlsqlconverter;

import io.hqlsqlconverter.cli.Cli;
import io.hqlsqlconverter.ui.MainWindow;

public final class Main {
    public static void main(String[] args) {
        if (args.length == 0) MainWindow.launch();
        else System.exit(new Cli(System.out, System.err).run(args));
    }
}
