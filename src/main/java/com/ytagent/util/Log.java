package com.ytagent.util;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** Console logger that also keeps the last lines in memory for the dashboard. */
public final class Log {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int KEEP = 400;
    private static final Deque<String> RECENT = new ArrayDeque<>();

    private Log() {}

    public static void info(String agent, String message) { emit("[" + agent + "] " + message); }

    public static void warn(String agent, String message) { emit("[" + agent + "] WARN " + message); }

    public static void error(String agent, String message) { emit("[" + agent + "] ERROR " + message); }

    private static void emit(String line) {
        String full = "[" + LocalTime.now().format(TIME) + "] " + line;
        System.out.println(full);
        System.out.flush();
        synchronized (RECENT) {
            RECENT.addLast(full);
            while (RECENT.size() > KEEP) RECENT.removeFirst();
        }
    }

    public static List<String> recent() {
        synchronized (RECENT) {
            return new ArrayList<>(RECENT);
        }
    }
}
