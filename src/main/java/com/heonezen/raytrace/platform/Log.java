package com.heonezen.raytrace.platform;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.function.Consumer;

// The mod's log: the server console through log4j, which every supported Minecraft version ships.
public final class Log {

    private static final Logger LOGGER = LogManager.getLogger("Raytrace");
    // Tests only: every message is handed here as well.
    private static volatile Consumer<String> sink;

    private Log() {}

    // Tests only: receive every message (null stops it).
    public static void capture(Consumer<String> consumer) {
        sink = consumer;
    }

    private static void note(String message) {
        Consumer<String> current = sink;
        if (current != null) {
            current.accept(message);
        }
    }

    public static void info(String message) {
        note(message);
        LOGGER.info(message);
    }

    public static void warning(String message) {
        note(message);
        LOGGER.warn(message);
    }

    public static void warning(String message, Throwable throwable) {
        note(message);
        LOGGER.warn(message, throwable);
    }

    public static void severe(String message) {
        note(message);
        LOGGER.error(message);
    }

    public static void severe(String message, Throwable throwable) {
        note(message);
        LOGGER.error(message, throwable);
    }

    // Detail for debugging; off unless the server's log configuration enables debug output for "Raytrace".
    public static void fine(String message) {
        LOGGER.debug(message);
    }

    public static void fine(String message, Throwable throwable) {
        LOGGER.debug(message, throwable);
    }
}
