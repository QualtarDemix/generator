package com.generator.model;

import java.util.List;

public class VideoPost {

    private final String postId;
    private final String postUri;
    private final String authorHandle;
    private final String authorDisplayName;
    private final String authorDid;
    private final String text;
    private final String videoAltText;
    private final List<String> hashtags;
    private final List<String> langs;
    private final String createdAt;
    private final String playlistUrl;
    private String thumbnailUrl;
    private final int likes;
    private final int reposts;
    private final int replies;
    private final int quotes;

    private String source = "bluesky";
    private String videoUrl;
    private int duration;
    private int views;
    private String downloadedFile;
    private String downloadedAt;
    private String discoveredVia;   // keyword that surfaced this video (e.g. "FIFA World Cup")

    public VideoPost(String postId, String postUri, String authorHandle, String authorDisplayName,
                     String authorDid, String text, String videoAltText, List<String> hashtags,
                     List<String> langs, String createdAt, String playlistUrl, String thumbnailUrl,
                     int likes, int reposts, int replies, int quotes) {
        this.postId = postId;
        this.postUri = postUri;
        this.authorHandle = authorHandle;
        this.authorDisplayName = authorDisplayName;
        this.authorDid = authorDid;
        this.text = text;
        this.videoAltText = videoAltText;
        this.hashtags = hashtags;
        this.langs = langs;
        this.createdAt = createdAt;
        this.playlistUrl = playlistUrl;
        this.thumbnailUrl = thumbnailUrl;
        this.likes = likes;
        this.reposts = reposts;
        this.replies = replies;
        this.quotes = quotes;
    }

    public int engagementScore() {
        return likes + (reposts * 2) + replies + quotes;
    }

    public String getPostId()            { return postId; }
    public String getPostUri()           { return postUri; }
    public String getAuthorHandle()      { return authorHandle; }
    public String getAuthorDisplayName() { return authorDisplayName; }
    public String getAuthorDid()         { return authorDid; }
    public String getText()              { return text; }
    public String getVideoAltText()      { return videoAltText; }
    public List<String> getHashtags()    { return hashtags; }
    public List<String> getLangs()       { return langs; }
    public String getCreatedAt()         { return createdAt; }
    public String getPlaylistUrl()       { return playlistUrl; }
    public String getThumbnailUrl()      { return thumbnailUrl; }
    public int getLikes()                { return likes; }
    public int getReposts()              { return reposts; }
    public int getReplies()              { return replies; }
    public int getQuotes()               { return quotes; }
    public String getSource()            { return source; }
    public String getVideoUrl()          { return videoUrl; }
    public int getDuration()             { return duration; }
    public int getViews()                { return views; }
    public String getDownloadedFile()    { return downloadedFile; }
    public String getDownloadedAt()      { return downloadedAt; }

    public void setThumbnailUrl(String thumbnailUrl)   { this.thumbnailUrl = thumbnailUrl; }
    public void setSource(String source)               { this.source = source; }
    public void setVideoUrl(String videoUrl)           { this.videoUrl = videoUrl; }
    public void setDuration(int duration)              { this.duration = duration; }
    public void setViews(int views)                    { this.views = views; }
    public void setDownloadedFile(String downloadedFile) { this.downloadedFile = downloadedFile; }
    public void setDownloadedAt(String downloadedAt)   { this.downloadedAt = downloadedAt; }
    public String getDiscoveredVia()                   { return discoveredVia; }
    public void setDiscoveredVia(String discoveredVia) { this.discoveredVia = discoveredVia; }
}
