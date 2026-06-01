package com.generator.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.generator.config.AppConfig;

import java.nio.file.Files;
import java.nio.file.Path;

public class UploadTracker {

    private static final Path LOG_FILE = Path.of(AppConfig.SHORTS_OUTPUT, "upload_log.json");
    private final ObjectMapper mapper;
    private ObjectNode log;

    public UploadTracker(ObjectMapper mapper) throws Exception {
        this.mapper = mapper;
        if (Files.exists(LOG_FILE)) {
            log = (ObjectNode) mapper.readTree(LOG_FILE.toFile());
        } else {
            log = mapper.createObjectNode();
        }
    }

    public boolean isUploaded(Path videoPath, String platform) {
        String key = videoPath.getFileName().toString();
        if (!log.has(key)) return false;
        for (var node : log.get(key)) {
            if (node.asText().equals(platform)) return true;
        }
        return false;
    }

    public void markUploaded(Path videoPath, String platform) throws Exception {
        String key = videoPath.getFileName().toString();
        if (!log.has(key)) log.set(key, mapper.createArrayNode());
        ((ArrayNode) log.get(key)).add(platform);
        Files.createDirectories(LOG_FILE.getParent());
        mapper.writerWithDefaultPrettyPrinter().writeValue(LOG_FILE.toFile(), log);
    }
}
