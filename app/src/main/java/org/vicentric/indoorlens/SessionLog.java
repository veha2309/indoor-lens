package org.vicentric.indoorlens;

import java.util.ArrayDeque;

/** A short session history containing only diagnostics explicitly recorded by the app. */
final class SessionLog {
    private static final int MAX_ENTRIES = 500;
    private final ArrayDeque<String> entries = new ArrayDeque<>();

    synchronized void add(long elapsedMs, String event) {
        if (entries.size() >= MAX_ENTRIES) entries.removeFirst();
        entries.addLast(elapsedMs + " ms  " + event);
    }

    synchronized String snapshot() {
        return String.join("\n", entries) + "\n";
    }
}
