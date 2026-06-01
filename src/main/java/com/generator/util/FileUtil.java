package com.generator.util;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;

public class FileUtil {

    public static void runCommand(String... args) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(true);
        Process process = pb.start();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            reader.lines().forEach(line -> {});
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new RuntimeException("Command failed with exit code " + exitCode + ": " + String.join(" ", args));
        }
    }

    public static String runCommandAndCapture(String... args) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(false);
        Process process = pb.start();

        String output;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            output = reader.lines().collect(Collectors.joining("\n"));
        }

        process.waitFor();
        return output;
    }

    public static void writeMetadata(Path dir, String title, String script) throws Exception {
        String content = """
                TITLE:
                %s

                SCRIPT:
                %s

                TAGS:
                #shorts #facts #didyouknow #fyp
                """.formatted(title, script);

        Files.writeString(dir.resolve("metadata.txt"), content);
    }
}
