package com.tomato.live.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.HashMap;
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

    private final RestClient client;
    private final boolean cloud;
    private final String model;

    public SupportRouter(@Value("${app.support.provider}") String provider,
                         @Value("${app.support.cloudflare-account}") String account,
                         @Value("${app.support.cloudflare-token}") String token,
                         @Value("${app.support.cloudflare-model}") String cloudModel,
                         @Value("${app.support.ollama-url}") String url,
                         @Value("${app.support.model}") String localModel,
                         @Value("${app.support.timeout}") Duration timeout) {
        var factory = new SimpleClientHttpRequestFactory();
        cloud = "cloudflare".equalsIgnoreCase(provider);
        factory.setConnectTimeout(Duration.ofSeconds(cloud ? 3 : 1));
        if (timeout.toMillis() < 1) throw new IllegalArgumentException("Support timeout must be positive");
        factory.setReadTimeout(timeout);
        var builder = RestClient.builder().requestFactory(factory);
        if (cloud) {
            if (!account.matches("[a-fA-F0-9]{32}") || token.isBlank() || cloudModel.isBlank()) {
                throw new IllegalArgumentException("Cloudflare requires an account ID, API token and model");
            }
            builder.baseUrl("https://api.cloudflare.com/client/v4/accounts/" + account + "/ai/v1")
                    .defaultHeaders(headers -> headers.setBearerAuth(token));
            model = cloudModel;
        } else if ("ollama".equalsIgnoreCase(provider)) {
            builder.baseUrl(url);
            model = localModel;
        } else {
            throw new IllegalArgumentException("SUPPORT_AI_PROVIDER must be ollama or cloudflare");
        }
        client = builder.build();
    }

    public Lookup choose(String question) {
        if (!model.isBlank()) {
            try {
                JsonNode result = client.post().uri(cloud ? "/chat/completions" : "/api/chat")
                        .body(requestBody(question)).retrieve().body(JsonNode.class);
                Lookup lookup = requestedTool(result);
                if (lookup != null) return lookup;
            } catch (RestClientException | IllegalArgumentException unavailable) {
                // Keep the same read-only lookups available during provider outages.
            }
        }
        String text = question.toLowerCase(Locale.ROOT);
        return text.matches("(?s).*\\b(late|delayed|delay|waiting|slow|stuck|taking|overdue|delays)\\b.*")
                ? Lookup.DELAY : Lookup.STATUS;
    }

    private Map<String, Object> requestBody(String question) {
        Map<String, Object> body = new HashMap<>();
        body.put("model", model);
        body.put("stream", false);
        body.put("messages", List.of(
                Map.of("role", "system", "content", "Call exactly one tool for the current customer. "
                        + "Use order_delay for lateness or waiting, otherwise order_status. No arguments."),
                Map.of("role", "user", "content", question)));
        body.put("tools", TOOLS);
        if (cloud) {
            body.put("temperature", 0);
            body.put("max_tokens", 256);
        } else {
            body.put("think", false);
            body.put("options", Map.of("temperature", 0, "num_predict", 128));
        }
        return body;
    }

    private Lookup requestedTool(JsonNode result) {
        if (result == null || result.has("error")) return null;
        JsonNode calls = result.at(cloud ? "/choices/0/message/tool_calls" : "/message/tool_calls");
        if (!calls.isArray() || calls.size() != 1) return null;
        JsonNode function = calls.get(0).path("function");
        JsonNode arguments = function.path("arguments");
        if (cloud && arguments.isTextual()) {
            if (!arguments.asText().matches("\\s*\\{\\s*}\\s*")) return null;
        } else if (!arguments.isObject() || !arguments.isEmpty()) {
            return null;
        }
        return switch (function.path("name").asText()) {
            case "order_status" -> Lookup.STATUS;
            case "order_delay" -> Lookup.DELAY;
            default -> null;
        };
    }
}
