package com.generator.upload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;

import java.awt.Desktop;
import java.io.File;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Uploads video to Snapchat Spotlight via the Public Profile API.
 *
 * OAuth: authorization_code, confidential client
 *   Auth URL  : https://accounts.snapchat.com/accounts/oauth2/auth
 *   Token URL : https://accounts.snapchat.com/login/oauth2/access_token
 *   Scope     : snapchat-profile-api
 *
 * Upload flow:
 *   1. AES-256-CBC encrypt video
 *   2. POST /v1/public_profiles/{id}/media          → create container (returns media_id + upload path)
 *   3. POST /us/v1/public_profiles/{id}/media/{mid}/multipart-upload  (action=ADD per chunk, then action=FINALIZE)
 *   4. POST /v1/public_profiles/{id}/spotlights     → publish
 *
 * Docs: https://developers.snap.com/api/marketing-api/Public-Profile-API/ProfileAssetManagement
 */
public class SnapchatUploadService {

    private static final String OAUTH_AUTH_URL  = "https://accounts.snapchat.com/accounts/oauth2/auth";
    private static final String OAUTH_TOKEN_URL = "https://accounts.snapchat.com/login/oauth2/access_token";
    private static final String OAUTH_SCOPE     = "snapchat-profile-api";
    private static final String API_BASE        = "https://businessapi.snapchat.com";
    private static final String REDIRECT_URI    = "https://cosponsor-subsoil-purr.ngrok-free.dev/api/snapchat/callback";
    private static final int    CALLBACK_PORT   = 8080;
    private static final int    CHUNK_SIZE      = 32 * 1024 * 1024; // 32 MB

    private final OkHttpClient client;
    private final ObjectMapper mapper;
    private final String       clientId;
    private final String       clientSecret;
    private final String       publicProfileId;
    private final String       tokenFilePath;

    public SnapchatUploadService(OkHttpClient client, ObjectMapper mapper,
                                 String clientId, String clientSecret,
                                 String publicProfileId, String tokenFilePath) {
        this.client          = client;
        this.mapper          = mapper;
        this.clientId        = clientId;
        this.clientSecret    = clientSecret;
        this.publicProfileId = publicProfileId;
        this.tokenFilePath   = tokenFilePath;
    }

    // ── Auth ──────────────────────────────────────────────────────────────

    private String getAccessToken() throws Exception {
        File tokenFile = new File(tokenFilePath);
        if (tokenFile.exists()) {
            JsonNode saved = mapper.readTree(tokenFile);
            String rt = saved.path("refresh_token").asText(null);
            if (rt != null && !rt.isEmpty()) {
                try { return refreshToken(tokenFile, rt); }
                catch (Exception e) {
                    System.out.println("[Snapchat] Refresh failed: " + e.getMessage() + " — re-authorizing");
                }
            }
            String at = saved.path("access_token").asText(null);
            if (at != null && !at.isEmpty()) return at;
        }
        return authorizeInteractive(tokenFile);
    }

    private String authorizeInteractive(File tokenFile) throws Exception {
        String authUrl = OAUTH_AUTH_URL
                + "?client_id="    + clientId
                + "&redirect_uri=" + java.net.URLEncoder.encode(REDIRECT_URI, "UTF-8")
                + "&response_type=code"
                + "&scope="        + java.net.URLEncoder.encode(OAUTH_SCOPE, "UTF-8")
                + "&state=snap-auth";

        System.out.println("[Snapchat] Authorization required.");
        System.out.println("[Snapchat] Open this URL in your browser:");
        System.out.println("  " + authUrl);

        String[] code = {null};
        com.sun.net.httpserver.HttpServer srv = null;
        // Retry binding in case a previous timed-out auth left the port occupied
        for (int attempt = 0; attempt < 10; attempt++) {
            try {
                srv = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(CALLBACK_PORT), 0);
                break;
            } catch (java.net.BindException e) {
                System.out.println("[Snapchat] Port " + CALLBACK_PORT + " busy, waiting... (attempt " + (attempt+1) + ")");
                Thread.sleep(2000);
            }
        }
        if (srv == null) throw new RuntimeException("Port " + CALLBACK_PORT + " still busy after retries — restart the app");

        final com.sun.net.httpserver.HttpServer srvFinal = srv;
        srv.createContext("/api/snapchat/callback", ex -> {
            String q = ex.getRequestURI().getQuery();
            if (q != null) for (String kv : q.split("&"))
                if (kv.startsWith("code=")) { code[0] = java.net.URLDecoder.decode(kv.substring(5), "UTF-8"); break; }
            String msg = "Snapchat authorized! You can close this window.";
            ex.sendResponseHeaders(200, msg.getBytes().length);
            ex.getResponseBody().write(msg.getBytes()); ex.close();
            srvFinal.stop(1);
        });
        srv.start();

        try { Desktop.getDesktop().browse(URI.create(authUrl)); } catch (Exception ignored) {}

        long deadline = System.currentTimeMillis() + 5 * 60_000L;
        while (code[0] == null && System.currentTimeMillis() < deadline) Thread.sleep(500);
        if (code[0] == null) { srv.stop(1); throw new RuntimeException("Snapchat auth timed out after 5 min"); }

        return exchangeCode(tokenFile, code[0]);
    }

    private String exchangeCode(File tokenFile, String code) throws Exception {
        String creds = Base64.getEncoder().encodeToString((clientId + ":" + clientSecret).getBytes());
        RequestBody body = new FormBody.Builder()
                .add("grant_type",   "authorization_code")
                .add("code",         code)
                .add("redirect_uri", REDIRECT_URI)
                .build();
        try (Response resp = client.newCall(new Request.Builder()
                .url(OAUTH_TOKEN_URL).header("Authorization", "Basic " + creds).post(body).build()).execute()) {
            String raw = resp.body().string();
            System.out.println("[Snapchat] Token exchange (HTTP " + resp.code() + "): " + raw);
            JsonNode json = mapper.readTree(raw);
            if (!json.has("access_token")) throw new RuntimeException("Token exchange failed: " + raw);
            tokenFile.getParentFile().mkdirs();
            mapper.writerWithDefaultPrettyPrinter().writeValue(tokenFile, json);
            System.out.println("[Snapchat] Token saved.");
            return json.get("access_token").asText();
        }
    }

    private String refreshToken(File tokenFile, String refreshTok) throws Exception {
        String creds = Base64.getEncoder().encodeToString((clientId + ":" + clientSecret).getBytes());
        RequestBody body = new FormBody.Builder()
                .add("grant_type",    "refresh_token")
                .add("refresh_token", refreshTok)
                .build();
        try (Response resp = client.newCall(new Request.Builder()
                .url(OAUTH_TOKEN_URL).header("Authorization", "Basic " + creds).post(body).build()).execute()) {
            String raw = resp.body().string();
            JsonNode json = mapper.readTree(raw);
            if (!json.has("access_token")) throw new RuntimeException("Refresh failed: " + raw);
            mapper.writerWithDefaultPrettyPrinter().writeValue(tokenFile, json);
            System.out.println("[Snapchat] Token refreshed.");
            return json.get("access_token").asText();
        }
    }

    // ── Upload ────────────────────────────────────────────────────────────

    public String upload(Path videoPath, String title, String description, String hashtags) throws Exception {
        System.out.println("[Snapchat] Starting upload: " + videoPath.getFileName());
        String token = getAccessToken();

        // Step 1: AES-256-CBC encrypt
        byte[] key = new byte[32]; byte[] iv = new byte[16];
        new SecureRandom().nextBytes(key); new SecureRandom().nextBytes(iv);
        Path encPath = encryptFile(videoPath, key, iv);
        System.out.println("[Snapchat] Encrypted to: " + encPath);

        try {
            // Step 2: Create media container
            String mediaId = createMediaContainer(token, key, iv);
            System.out.println("[Snapchat] Container created, mediaId=" + mediaId);

            // Step 3: Multipart upload
            uploadMultipart(token, mediaId, encPath);
            System.out.println("[Snapchat] Upload complete");

            // Step 4: Post to Spotlight
            return postSpotlight(token, mediaId, title, description, hashtags);
        } finally {
            Files.deleteIfExists(encPath);
        }
    }

    private Path encryptFile(Path src, byte[] key, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        Path tmp = Files.createTempFile("snap_enc_", ".bin");
        try (InputStream in = Files.newInputStream(src);
             var out = Files.newOutputStream(tmp)) {
            byte[] buf = new byte[CHUNK_SIZE]; int n;
            while ((n = in.read(buf)) != -1) {
                byte[] enc = cipher.update(buf, 0, n);
                if (enc != null) out.write(enc);
            }
            byte[] last = cipher.doFinal();
            if (last != null) out.write(last);
        }
        return tmp;
    }

    private String createMediaContainer(String token, byte[] key, byte[] iv) throws Exception {
        String keyB64 = Base64.getEncoder().encodeToString(key);
        String ivB64  = Base64.getEncoder().encodeToString(iv);
        String body   = mapper.createObjectNode()
                .put("type", "VIDEO")
                .put("name", "upload")
                .put("key",  keyB64)
                .put("iv",   ivB64)
                .toString();

        Request req = new Request.Builder()
                .url(API_BASE + "/v1/public_profiles/" + publicProfileId + "/media")
                .header("Authorization", "Bearer " + token)
                .post(RequestBody.create(body, MediaType.get("application/json")))
                .build();

        try (Response resp = client.newCall(req).execute()) {
            String raw = resp.body().string();
            System.out.println("[Snapchat] Create container (HTTP " + resp.code() + "): " + raw);
            if (!resp.isSuccessful())
                throw new RuntimeException("Create container failed (HTTP " + resp.code() + "): " + raw);
            JsonNode json = mapper.readTree(raw);
            String mediaId = json.path("media_id").asText(json.path("id").asText(""));
            if (mediaId.isEmpty()) throw new RuntimeException("No media_id in response: " + raw);
            return mediaId;
        }
    }

    private void uploadMultipart(String token, String mediaId, Path encPath) throws Exception {
        String uploadUrl = API_BASE + "/us/v1/public_profiles/" + publicProfileId
                + "/media/" + mediaId + "/multipart-upload";
        long totalBytes = Files.size(encPath);
        int totalChunks = (int) Math.ceil((double) totalBytes / CHUNK_SIZE);
        System.out.println("[Snapchat] Uploading " + totalChunks + " chunk(s)...");

        try (InputStream in = Files.newInputStream(encPath)) {
            byte[] buf = new byte[CHUNK_SIZE];
            int partNum = 1; int bytesRead;
            while ((bytesRead = readFully(in, buf)) > 0) {
                byte[] chunk = bytesRead == buf.length ? buf : java.util.Arrays.copyOf(buf, bytesRead);
                RequestBody reqBody = new MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("action",      "ADD")
                        .addFormDataPart("part_number", String.valueOf(partNum))
                        .addFormDataPart("file",        "chunk",
                                RequestBody.create(chunk, MediaType.get("application/octet-stream")))
                        .build();
                try (Response resp = client.newCall(new Request.Builder()
                        .url(uploadUrl).header("Authorization", "Bearer " + token)
                        .post(reqBody).build()).execute()) {
                    String raw = resp.body().string();
                    if (!resp.isSuccessful() && resp.code() != 308)
                        throw new RuntimeException("Chunk " + partNum + " failed (HTTP " + resp.code() + "): " + raw);
                    System.out.println("[Snapchat] Chunk " + partNum + "/" + totalChunks + " sent");
                }
                partNum++;
            }
        }

        // Finalize
        RequestBody finalBody = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("action", "FINALIZE")
                .build();
        try (Response resp = client.newCall(new Request.Builder()
                .url(uploadUrl).header("Authorization", "Bearer " + token)
                .post(finalBody).build()).execute()) {
            String raw = resp.body().string();
            System.out.println("[Snapchat] Finalize (HTTP " + resp.code() + "): " + raw);
            if (!resp.isSuccessful())
                throw new RuntimeException("Finalize failed (HTTP " + resp.code() + "): " + raw);
        }
    }

    private static int readFully(InputStream in, byte[] buf) throws Exception {
        int total = 0;
        while (total < buf.length) {
            int n = in.read(buf, total, buf.length - total);
            if (n == -1) break;
            total += n;
        }
        return total;
    }

    private String postSpotlight(String token, String mediaId, String title,
                                 String description, String hashtags) throws Exception {
        String caption = title != null && !title.isBlank() ? title : (description != null ? description : "");
        if (hashtags != null && !hashtags.isBlank()) caption = caption + " " + hashtags;
        if (caption.length() > 250) caption = caption.substring(0, 247) + "...";

        String body = mapper.createObjectNode()
                .put("media_id",    mediaId)
                .put("description", caption)
                .put("locale",      "en_US")
                .toString();

        Request req = new Request.Builder()
                .url(API_BASE + "/v1/public_profiles/" + publicProfileId + "/spotlights")
                .header("Authorization", "Bearer " + token)
                .post(RequestBody.create(body, MediaType.get("application/json")))
                .build();

        try (Response resp = client.newCall(req).execute()) {
            String raw = resp.body().string();
            System.out.println("[Snapchat] Post spotlight (HTTP " + resp.code() + "): " + raw);
            if (!resp.isSuccessful())
                throw new RuntimeException("Spotlight post failed (HTTP " + resp.code() + "): " + raw);
            JsonNode json = mapper.readTree(raw);
            String id = json.path("id").asText(json.path("spotlight_id").asText(mediaId));
            return "https://www.snapchat.com/spotlight/" + id;
        }
    }
}
