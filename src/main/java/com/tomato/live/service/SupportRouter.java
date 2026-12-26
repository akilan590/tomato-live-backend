package com.tomato.live.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;

@Service
public class SupportRouter {
    public enum Lookup { STATUS, DELAY }

    private final RestClient ollama;
    private final String model;

    public SupportRouter(@Value("${app.support.ollama-url}") String url,
                         @Value("${app.support.model}") String model,
                         @Value("${app.support.timeout}") Duration timeout) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(1));
        if (timeout.toMillis() < 1) throw new IllegalArgumentException("Support timeout must be positive");
        factory.setReadTimeout(timeout);
        this.ollama = RestClient.builder().baseUrl(url).requestFactory(factory).build();
        this.model = model;
    }

    public Lookup choose(String question) {
        if (!model.isBlank()) {
            try {
                JsonNode result = ollama.post().uri("/api/generate").body(Map.of(
                        "model", model, "stream", false, "think", false,
                        "system", "Choose one order lookup. Reply DELAY for lateness or reasons for waiting. "
                                + "Reply STATUS for location, progress or ETA. Output only the lookup name.",
                        "prompt", question,
                        "options", Map.of("temperature", 0, "num_predict", 8)
                )).retrieve().body(JsonNode.class);
                if (result != null) {
                    String choice = result.path("response").asText().strip();
                    if (choice.equals("DELAY")) return Lookup.DELAY;
                    if (choice.equals("STATUS")) return Lookup.STATUS;
                }
            } catch (RestClientException unavailable) {
                // The same read-only lookups work without Ollama.
            }
        }
        String text = question.toLowerCase(Locale.ROOT);
        return text.matches("(?s).*\\b(late|delayed|delay|waiting|slow|stuck|taking)\\b.*")
                ? Lookup.DELAY : Lookup.STATUS;
    }
}
