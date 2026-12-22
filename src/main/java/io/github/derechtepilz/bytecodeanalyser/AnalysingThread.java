package io.github.derechtepilz.bytecodeanalyser;

import java.nio.file.Path;

public class AnalysingThread extends Thread {

    private final Path modulePath;

    public AnalysingThread(String name, Path modulePath) {
        super(name);
        this.modulePath = modulePath;
    }

    private void log(String message) {
        IO.println("[" + getName() + "] " + message);
    }
}
