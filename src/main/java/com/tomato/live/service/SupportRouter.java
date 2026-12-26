package com.tomato.live.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class SupportRouter {
    public enum Lookup { STATUS, DELAY }

    private static final List<Map<String, Object>> TOOLS = List.of(
            tool("order_status", "Read current order progress, rider position and estimated arrival."),
            tool("order_delay", "Check why the current order is late or taking longer than expected."));

    private static Map<String, Object> tool(String name, String description) {
        return Map.of("type", "function", "function", Map.of(
                "name", name, "description", description,
                "parameters", Map.of("type", "object", "properties", Map.of(), "additionalProperties", false)));
    }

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
                JsonNode result = ollama.post().uri("/api/chat").body(Map.of(
                        "model", model, "stream", false, "think", false,
                        "messages", List.of(
                                Map.of("role", "system", "content", "Call exactly one tool for the current customer. "
                                        + "Use order_delay for lateness or waiting, otherwise order_status. No arguments."),
                                Map.of("role", "user", "content", question)),
                        "tools", TOOLS,
                        "options", Map.of("temperature", 0, "num_predict", 128)
                )).retrieve().body(JsonNode.class);
                Lookup lookup = requestedTool(result);
                if (lookup != null) return lookup;
            } catch (RestClientException | IllegalArgumentException unavailable) {
                // The same read-only lookups work without Ollama.
            }
        }
        String text = question.toLowerCase(Locale.ROOT);
        return text.matches("(?s).*\\b(late|delayed|delay|waiting|slow|stuck|taking|overdue|delays)\\b.*")
                ? Lookup.DELAY : Lookup.STATUS;
    }

    private Lookup requestedTool(JsonNode result) {
        if (result == null || result.has("error")) return null;
        JsonNode calls = result.at("/message/tool_calls");
        if (!calls.isArray() || calls.size() != 1) return null;
        JsonNode function = calls.get(0).path("function");
        JsonNode arguments = function.path("arguments");
        if (!arguments.isObject() || !arguments.isEmpty()) return null;
        return switch (function.path("name").asText()) {
            case "order_status" -> Lookup.STATUS;
            case "order_delay" -> Lookup.DELAY;
            default -> null;
        };
    }
}
