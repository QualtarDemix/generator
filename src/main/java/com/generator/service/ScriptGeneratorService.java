package com.generator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import com.generator.model.ShortScript;
import okhttp3.*;

public class ScriptGeneratorService {

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public ScriptGeneratorService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    public ShortScript generate(String topic) throws Exception {
        System.out.println("\nWriting script about: " + topic);

        String prompt = """
                You are writing a script for a YouTube Short (under 55 seconds when read aloud).
                Topic: %s

                Rules:
                - Start with a HOOK that grabs attention in the first 3 words
                - Keep total word count between 80-100 words
                - Be conversational, energetic, punchy
                - End with: Follow for more!
                - No hashtags, no emojis, plain text only

                Also suggest ONE short keyword (1-3 words) for a background video on Pexels.

                Respond ONLY in this exact JSON format, nothing else:
                {"title": "catchy video title under 60 chars", "script": "full script here", "pexels_query": "keyword"}
                """.formatted(topic);

        String requestBody = mapper.writeValueAsString(mapper.createObjectNode()
            .put("model", AppConfig.GROQ_MODEL)
            .put("temperature", 0.9)
            .put("max_tokens", 500)
            .set("messages", mapper.createArrayNode()
                .add(mapper.createObjectNode()
                    .put("role", "user")
                    .put("content", prompt))));

        Request request = new Request.Builder()
            .url(AppConfig.GROQ_API_URL)
            .header("Authorization", "Bearer " + AppConfig.GROQ_API_KEY)
            .header("Content-Type", "application/json")
            .post(RequestBody.create(requestBody, MediaType.get("application/json")))
            .build();

        try (Response response = client.newCall(request).execute()) {
            String responseBody = response.body().string();
            JsonNode root = mapper.readTree(responseBody);
            String raw = root.at("/choices/0/message/content").asText().trim();

            raw = raw.replace("```json", "").replace("```", "").trim();

            JsonNode parsed = mapper.readTree(raw);
            String title       = parsed.get("title").asText();
            String script      = parsed.get("script").asText();
            String pexelsQuery = parsed.has("pexels_query") ? parsed.get("pexels_query").asText() : "nature";

            System.out.println("Title:  " + title);
            System.out.println("Script: " + script.substring(0, Math.min(80, script.length())) + "...");

            return new ShortScript(title, script, pexelsQuery);
        }
    }
}
