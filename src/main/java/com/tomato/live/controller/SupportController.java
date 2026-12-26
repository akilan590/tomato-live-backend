package com.tomato.live.controller;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.live.service.SupportRouter;
import com.tomato.live.service.SupportService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
public class SupportController {
    private final SupportRouter router;
    private final SupportService support;

    public SupportController(SupportRouter router, SupportService support) {
        this.router = router;
        this.support = support;
    }

    public record Question(@NotBlank @Size(max = 500) String question) {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public static Question from(JsonNode body) {
            if (!body.isObject() || body.size() != 1 || !body.path("question").isTextual()) {
                throw new IllegalArgumentException("Expected only a text question");
            }
            return new Question(body.get("question").textValue());
        }
    }

    @PostMapping("/api/support/ask")
    public SupportService.Answer ask(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Question request) {
        return support.answer(UUID.fromString(jwt.getSubject()), router.choose(request.question()));
    }
}
