package com.generator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;

import java.util.List;

public class MetadataHumanizerService {

    public record HumanizedMeta(String title, String description, String hashtags) {}

    public MetadataHumanizerService(OkHttpClient client, ObjectMapper mapper) {}

    /**
     * Returns original metadata as-is. Only fills in fields that are completely missing.
     * Title fallback: "video". Description fallback: title. Hashtags fallback: trendingHashtags.
     */
    public HumanizedMeta humanize(String originalTitle, String originalDesc,
                                   List<String> originalTags, String trendingHashtags) {
        String rawTitle = (originalTitle != null && !originalTitle.isBlank()) ? originalTitle : "video";
        // YouTube limit = 100 chars, Facebook/Dailymotion = 255. Truncate to 100 to be safe across all platforms.
        String title = rawTitle.length() > 100 ? rawTitle.substring(0, 97) + "..." : rawTitle;

        String description = (originalDesc != null && !originalDesc.isBlank()) ? originalDesc : title;

        String hashtags;
        if (!originalTags.isEmpty()) {
            hashtags = "#" + String.join(" #", originalTags);
        } else if (trendingHashtags != null && !trendingHashtags.isBlank()) {
            hashtags = trendingHashtags;
        } else {
            hashtags = "";
        }

        return new HumanizedMeta(title, description, hashtags);
    }
}
