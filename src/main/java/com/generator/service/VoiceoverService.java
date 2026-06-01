package com.generator.service;

import com.generator.config.AppConfig;
import com.generator.util.FileUtil;

import java.nio.file.Path;

public class VoiceoverService {

    public void generate(String script, Path outputMp3) throws Exception {
        System.out.println("Generating voiceover...");

        Path aiffPath = outputMp3.resolveSibling(
            outputMp3.getFileName().toString().replace(".mp3", ".aiff")
        );

        FileUtil.runCommand(
            "say", "-v", AppConfig.MACOS_VOICE,
            "-r", String.valueOf(AppConfig.VOICE_SPEED),
            "-o", aiffPath.toString(),
            script
        );

        FileUtil.runCommand(
            "ffmpeg", "-y",
            "-i", aiffPath.toString(),
            "-codec:a", "libmp3lame",
            "-qscale:a", "2",
            outputMp3.toString()
        );

        aiffPath.toFile().delete();
        System.out.println("Voiceover done");
    }
}
