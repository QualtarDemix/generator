package com.generator.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Represents one upload worker (account set) loaded from workers.json.
 * Each worker has independent credentials for every platform.
 * Workers with missing/blank YouTube tokenDir are skipped at startup.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WorkerConfig(
    String id,
    String name,
    String niche,   // e.g. "cricket", "bhojpuri", "comedy" — locks worker to content cluster
    YoutubeWorkerConfig youtube,
    FacebookWorkerConfig facebook,
    InstagramWorkerConfig instagram,
    DailymotionWorkerConfig dailymotion,
    SnapchatWorkerConfig snapchat,
    java.util.List<String> disabledPlatforms   // platforms to skip for this worker, e.g. ["youtube-short","youtube-video"]
) {
    public java.util.List<String> disabledPlatforms() {
        return disabledPlatforms != null ? disabledPlatforms : java.util.List.of();
    }
    /** Worker is only usable if YouTube (minimum required platform) is configured. */
    public boolean isEnabled() {
        return youtube != null && youtube.isConfigured();
    }

    public String uploadLogPath() {
        return "./media/upload_log_" + id + ".json";
    }

    public String runStatePath() {
        return "./media/.run_state_" + id;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record YoutubeWorkerConfig(String tokenDir, String secretsFile) {
        public boolean isConfigured() {
            return tokenDir != null && !tokenDir.isBlank();
        }
        public String resolvedSecretsFile() {
            return (secretsFile != null && !secretsFile.isBlank())
                ? secretsFile : "client_secrets.json";
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FacebookWorkerConfig(String pageId, String userToken) {
        public boolean isConfigured() {
            return pageId   != null && !pageId.isBlank()
                && userToken != null && !userToken.isBlank();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record InstagramWorkerConfig(String userId, String accessToken) {
        public boolean isConfigured() {
            return userId      != null && !userId.isBlank()
                && accessToken != null && !accessToken.isBlank();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DailymotionWorkerConfig(
        String apiKey, String apiSecret, String tokenFile
    ) {
        public boolean isConfigured() {
            return apiKey    != null && !apiKey.isBlank()
                && apiSecret != null && !apiSecret.isBlank();
        }
        public String resolvedTokenFile() {
            return (tokenFile != null && !tokenFile.isBlank())
                ? tokenFile : "./media/dailymotion_token.json";
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SnapchatWorkerConfig(
        String clientId, String clientSecret, String publicProfileId, String tokenFile
    ) {
        public boolean isConfigured() {
            return clientId       != null && !clientId.isBlank()
                && clientSecret   != null && !clientSecret.isBlank()
                && publicProfileId != null && !publicProfileId.isBlank();
        }
        public String resolvedTokenFile() {
            return (tokenFile != null && !tokenFile.isBlank())
                ? tokenFile : "./media/snapchat_token.json";
        }
    }
}
