package com.generator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.util.FileUtil;

import java.nio.file.Path;

public class VideoAssemblyService {

    private final ObjectMapper mapper;

    public VideoAssemblyService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public void assemble(Path videoPath, Path audioPath, Path outputPath, boolean hasVideo) throws Exception {
        System.out.println("Assembling Short...");

        String probeOutput = FileUtil.runCommandAndCapture(
            "ffprobe", "-v", "quiet",
            "-print_format", "json",
            "-show_streams",
            audioPath.toString()
        );

        JsonNode probeJson = mapper.readTree(probeOutput);
        String duration = probeJson.at("/streams/0/duration").asText();

        if (hasVideo) {
            FileUtil.runCommand(
                "ffmpeg", "-y",
                "-stream_loop", "-1",
                "-i", videoPath.toString(),
                "-i", audioPath.toString(),
                "-vf", "scale=1080:1920:force_original_aspect_ratio=increase,crop=1080:1920",
                "-map", "0:v",
                "-map", "1:a",
                "-t", duration,
                "-c:v", "libx264",
                "-preset", "fast",
                "-crf", "23",
                "-c:a", "aac",
                "-b:a", "128k",
                "-r", "30",
                "-pix_fmt", "yuv420p",
                outputPath.toString()
            );
        } else {
            FileUtil.runCommand(
                "ffmpeg", "-y",
                "-f", "lavfi",
                "-i", "color=c=0x0f0f1a:size=1080x1920:rate=30",
                "-i", audioPath.toString(),
                "-t", duration,
                "-c:v", "libx264",
                "-preset", "fast",
                "-crf", "23",
                "-c:a", "aac",
                "-b:a", "128k",
                "-pix_fmt", "yuv420p",
                outputPath.toString()
            );
        }

        System.out.println("Short ready: " + outputPath);
    }
}
