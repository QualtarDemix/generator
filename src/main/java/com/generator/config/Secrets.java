package com.generator.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Properties;

public final class Secrets {
    private static final Properties LOCAL = load();

    private Secrets() {}

    private static Properties load() {
        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(Path.of("secrets.properties"))) {
            properties.load(reader);
        } catch (NoSuchFileException ignored) {
            // Environment-only deployments do not need a local file.
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read secrets.properties", e);
        }
        return properties;
    }

    public static String get(String name) {
        return System.getenv().getOrDefault(name, LOCAL.getProperty(name, ""));
    }
}
