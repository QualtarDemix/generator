package com.generator.upload;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.nio.file.Paths;

public class RumbleUploadService {

    private static final String NODE_PATH   = "/Users/mohdfarrukh.chishti/.nvm/versions/node/v20.20.1/bin/node";
    private static final String SCRIPT_PATH = Paths.get("rumble-upload.js").toAbsolutePath().toString();

    public String upload(Path videoPath, String title, String description) throws Exception {
        System.out.println("Starting Rumble upload (browser automation)...");

        ProcessBuilder pb = new ProcessBuilder(
            NODE_PATH,
            SCRIPT_PATH,
            videoPath.toAbsolutePath().toString(),
            title,
            description
        );
        pb.redirectErrorStream(false);
        pb.directory(Paths.get("rumble-upload.js").toAbsolutePath().getParent().toFile());

        Process process = pb.start();

        new Thread(() -> {
            try (BufferedReader err = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
                String line;
                while ((line = err.readLine()) != null) {
                    System.out.println("  [rumble] " + line);
                }
            } catch (Exception ignored) {}
        }).start();

        String videoUrl = null;
        try (BufferedReader out = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = out.readLine()) != null) {
                if (line.startsWith("RUMBLE_URL:")) {
                    videoUrl = line.substring("RUMBLE_URL:".length()).trim();
                }
            }
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new RuntimeException("Rumble upload script exited with code " + exitCode);
        }

        if (videoUrl == null) {
            throw new RuntimeException("No video URL returned from Rumble upload");
        }

        System.out.println("Uploaded to Rumble! " + videoUrl);
        return videoUrl;
    }
}
