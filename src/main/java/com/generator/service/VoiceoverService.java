package com.generator.service;

import com.generator.config.AppConfig;
import com.generator.util.FileUtil;

import java.nio.file.Path;

public class VoiceoverService {

    public void generate(String script, Path outputMp3) throws Exception {
        generate(script, outputMp3, AppConfig.MACOS_VOICE, AppConfig.VOICE_SPEED);
    }

    /**
     * Generate a voiceover with a specific voice and speaking rate.
     * @param voice  macOS voice name (e.g. "Samantha", "Daniel", "Alex")
     * @param speed  words per minute (default 175; use ~150 for atmospheric narration)
     */
    public void generate(String script, Path outputMp3, String voice, int speed) throws Exception {
        System.out.println("Generating voiceover (voice=" + voice + " rate=" + speed + ")...");

        Path aiffPath = outputMp3.resolveSibling(
            outputMp3.getFileName().toString().replace(".mp3", ".aiff")
        );

        FileUtil.runCommand(
            "say", "-v", voice,
            "-r", String.valueOf(speed),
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
