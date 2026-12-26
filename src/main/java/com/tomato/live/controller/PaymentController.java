package com.tomato.live.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.tomato.live.dto.PaymentEvent;
import com.tomato.live.security.WebhookSignatureVerifier;
import com.tomato.live.service.PaymentService;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class PaymentController {
    private static final int MAX_BODY_BYTES = 16 * 1024;
    private final WebhookSignatureVerifier signatures;
    private final ObjectReader reader;
    private final Validator validator;
    private final PaymentService payments;

    public PaymentController(WebhookSignatureVerifier signatures, ObjectMapper mapper,
                             Validator validator, PaymentService payments) {
        this.signatures = signatures;
        this.reader = mapper.readerFor(PaymentEvent.class)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.validator = validator;
        this.payments = payments;
    }

    @Operation(summary = "Record a verified payment",
            description = "X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, timestamp + '.' + raw body)>. Five minute tolerance.",
            requestBody = @RequestBody(required = true,
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = PaymentEvent.class))))
    @PostMapping("/api/payments/webhook")
    public Map<String, String> webhook(@io.swagger.v3.oas.annotations.Parameter(required = true)
                                       @RequestHeader(value = "X-Signature", required = false) String signature,
                                       HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Payment event too large");
        }
        signatures.verify(signature, body);
        payments.process(parse(body));
        return Map.of("status", "processed");
    }

    private PaymentEvent parse(byte[] body) {
        PaymentEvent event;
        try {
            event = reader.readValue(body);
        } catch (IOException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed payment event");
        }
        if (event == null || !validator.validate(event).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid payment event fields");
        }
        return event;
    }
}
