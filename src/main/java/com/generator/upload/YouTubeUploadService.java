package com.generator.upload;

import com.google.api.client.auth.oauth2.Credential;
import com.google.api.client.extensions.java6.auth.oauth2.AuthorizationCodeInstalledApp;
import com.google.api.client.extensions.jetty.auth.oauth2.LocalServerReceiver;
import com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeFlow;
import com.google.api.client.googleapis.auth.oauth2.GoogleClientSecrets;
import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.client.http.InputStreamContent;
import com.google.api.client.json.jackson2.JacksonFactory;
import com.google.api.client.util.store.FileDataStoreFactory;
import com.google.api.services.youtube.YouTube;
import com.google.api.services.youtube.model.Comment;
import com.google.api.services.youtube.model.CommentSnippet;
import com.google.api.services.youtube.model.CommentThread;
import com.google.api.services.youtube.model.CommentThreadSnippet;
import com.google.api.services.youtube.model.Video;
import com.google.api.services.youtube.model.VideoSnippet;
import com.google.api.services.youtube.model.VideoStatus;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class YouTubeUploadService {

    private static final String APPLICATION_NAME = "Generator";
    private static final JacksonFactory JSON_FACTORY = JacksonFactory.getDefaultInstance();
    private static final List<String> SCOPES = List.of(
            "https://www.googleapis.com/auth/youtube.upload",
            "https://www.googleapis.com/auth/youtube.readonly",
            "https://www.googleapis.com/auth/youtube.force-ssl"  // required for commentThreads.insert
    );

    private final YouTube youtube;
    private String  defaultLanguage = null;  // e.g. "hi" for Hindi/Bhojpuri uploads
    private boolean madeForKids     = false;
    private String  categoryId      = "24";  // 10=Music 17=Sports 23=Comedy 24=Entertainment

    public YouTubeUploadService() throws Exception { this("./tokens"); }

    public YouTubeUploadService(String tokenDir) throws Exception {
        this(tokenDir, "client_secrets.json");
    }

    public YouTubeUploadService(String tokenDir, String secretsFile) throws Exception {
        Credential credential = authorize(tokenDir, secretsFile);
        this.youtube = new YouTube.Builder(
            GoogleNetHttpTransport.newTrustedTransport(),
            JSON_FACTORY,
            credential
        ).setApplicationName(APPLICATION_NAME)
                .setHttpRequestInitializer(request -> {
                    credential.initialize(request);
                    request.setConnectTimeout(3 * 60000);
                    request.setReadTimeout(10 * 60000);
                })
                .build();
    }

    private Credential authorize(String tokenDir, String secretsFile) throws Exception {
        GoogleClientSecrets clientSecrets = GoogleClientSecrets.load(
            JSON_FACTORY,
            new FileReader(secretsFile)
        );

        GoogleAuthorizationCodeFlow flow = new GoogleAuthorizationCodeFlow.Builder(
            GoogleNetHttpTransport.newTrustedTransport(),
            JSON_FACTORY,
            clientSecrets,
            SCOPES
        )
        .setDataStoreFactory(new FileDataStoreFactory(new File(tokenDir)))
        .setAccessType("offline")
        .build();

        LocalServerReceiver receiver = new LocalServerReceiver.Builder()
            .setPort(-1)
            .build();

        return new AuthorizationCodeInstalledApp(flow, receiver).authorize("user");
    }

    public String uploadShort(Path videoPath, String title, String description, String hashtags) throws Exception {
        System.out.println("[YouTube] Uploading as Short...");
        // Shorts: title must contain #Shorts, ≤60s vertical video
        String shortTitle = title.contains("#Shorts") ? title : title + " #Shorts";
        if (shortTitle.length() > 100) shortTitle = shortTitle.substring(0, 97) + "...";
        return doUpload(videoPath, shortTitle, description, hashtags + " #Shorts", true);
    }

    public String uploadVideo(Path videoPath, String title, String description, String hashtags) throws Exception {
        System.out.println("[YouTube] Uploading as regular video...");
        return doUpload(videoPath, title, description, hashtags, false);
    }

    /** @deprecated use uploadShort or uploadVideo */
    public String upload(Path videoPath, String title, String description, String hashtags) throws Exception {
        return uploadShort(videoPath, title, description, hashtags);
    }

    /** Strips null bytes, control chars, and HTML tags; truncates to YouTube's 5000-char limit. */
    private static String sanitizeYouTubeDescription(String raw) {
        if (raw == null) return "";
        // Strip HTML tags
        String s = raw.replaceAll("<[^>]*>", " ");
        // Strip null bytes and non-printable control characters (keep \n \t)
        s = s.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]", "");
        // Collapse excessive whitespace/newlines
        s = s.replaceAll("[ \\t]+", " ").replaceAll("\\n{3,}", "\n\n").trim();
        // YouTube description limit is 5000 chars
        if (s.length() > 4900) s = s.substring(0, 4900).trim();
        return s;
    }

    private String doUpload(Path videoPath, String title, String description, String hashtags, boolean isShort) throws Exception {
        List<String> tags = new ArrayList<>();
        if (isShort) tags.add("shorts");
        for (String h : hashtags.split("\\s+")) {
            String t = h.replaceAll("#", "").trim();
            if (!t.isEmpty()) tags.add(t);
        }

        VideoSnippet snippet = new VideoSnippet();
        snippet.setTitle(title);
        snippet.setDescription(sanitizeYouTubeDescription(description + "\n\n" + hashtags));
        snippet.setTags(tags);
        snippet.setCategoryId(categoryId);
        if (defaultLanguage != null) {
            snippet.setDefaultLanguage(defaultLanguage);
            snippet.setDefaultAudioLanguage(defaultLanguage);
        }

        VideoStatus status = new VideoStatus();
        status.setPrivacyStatus("public");
        status.setSelfDeclaredMadeForKids(madeForKids);

        Video video = new Video();
        video.setSnippet(snippet);
        video.setStatus(status);

        File videoFile = videoPath.toFile();
        InputStreamContent mediaContent = new InputStreamContent(
                "video/mp4", new FileInputStream(videoFile));
        mediaContent.setLength(videoFile.length());

        YouTube.Videos.Insert insert = youtube.videos()
                .insert(List.of("snippet", "status"), video, mediaContent);

        final String label = isShort ? "[YouTube Short]" : "[YouTube Video]";
        insert.getMediaHttpUploader().setProgressListener(uploader -> {
            switch (uploader.getUploadState()) {
                case INITIATION_STARTED  -> System.out.println(label + " Starting upload...");
                case INITIATION_COMPLETE -> System.out.println(label + " Initiation complete...");
                case MEDIA_IN_PROGRESS   -> System.out.printf(label + " Uploading: %.1f%%%n", uploader.getProgress() * 100);
                case MEDIA_COMPLETE      -> System.out.println(label + " Upload complete!");
            }
        });

        Video uploaded = insert.execute();
        String videoId = uploaded.getId();
        String url = isShort
            ? "https://www.youtube.com/shorts/" + videoId
            : "https://www.youtube.com/watch?v=" + videoId;
        System.out.println(label + " Uploaded! " + url);
        return url;
    }

    /**
     * Posts a top-level comment from the channel owner on the given video.
     * Requires youtube.force-ssl scope — tokens must be re-authorised if this scope is new.
     * Note: the YouTube Data API v3 has no endpoint to programmatically *pin* a comment;
     * this posts it as the first owner comment which is prominently displayed.
     */
    public void postComment(String videoId, String text) {
        if (videoId == null || videoId.isBlank() || text == null || text.isBlank()) return;
        try {
            CommentSnippet commentSnippet = new CommentSnippet()
                    .setTextOriginal(text);
            Comment topLevel = new Comment()
                    .setSnippet(commentSnippet);
            CommentThreadSnippet threadSnippet = new CommentThreadSnippet()
                    .setVideoId(videoId)
                    .setTopLevelComment(topLevel);
            CommentThread thread = new CommentThread()
                    .setSnippet(threadSnippet);
            youtube.commentThreads().insert(List.of("snippet"), thread).execute();
            System.out.println("[YouTube] Comment posted: " + text);
        } catch (Exception e) {
            System.out.println("[YouTube] Comment post failed (non-fatal): " + e.getMessage());
        }
    }

    /** Upload a custom thumbnail for an already-uploaded video. Fails silently if not permitted. */
    public void setThumbnail(String videoId, java.nio.file.Path thumbPath) {
        if (videoId == null || thumbPath == null || !java.nio.file.Files.exists(thumbPath)) return;
        try {
            com.google.api.client.http.FileContent thumbContent =
                new com.google.api.client.http.FileContent("image/jpeg", thumbPath.toFile());
            youtube.thumbnails().set(videoId, thumbContent).execute();
            System.out.println("[YouTube] Thumbnail set for " + videoId);
        } catch (Exception e) {
            System.out.println("[YouTube] Thumbnail set failed (non-fatal): " + e.getMessage());
        }
    }

    public void setDefaultLanguage(String lang) { this.defaultLanguage = lang; }
    public void setMadeForKids(boolean val)      { this.madeForKids = val; }
    public void setCategoryId(String id)         { this.categoryId = id; }

    /** Extracts video ID from a YouTube URL (shorts or watch). */
    public static String extractVideoId(String url) {
        if (url == null) return null;
        if (url.contains("/shorts/")) return url.substring(url.lastIndexOf("/shorts/") + 8).split("[?&]")[0];
        if (url.contains("v="))       return url.substring(url.indexOf("v=") + 2).split("[?&]")[0];
        return null;
    }
}
