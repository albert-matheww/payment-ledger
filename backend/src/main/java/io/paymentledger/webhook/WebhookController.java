package io.paymentledger.webhook;

import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class WebhookController {
    private final WebhookReceiver receiver;

    WebhookController(WebhookReceiver receiver) {
        this.receiver = receiver;
    }

    /** The body is taken as text: re-serialising it would break the signature. */
    @PostMapping("/hooks/{gateway}/{tenant}")
    Map<String, Boolean> receive(@PathVariable String gateway, @PathVariable UUID tenant,
            @RequestBody String body, HttpServletRequest request) {
        boolean fresh = receiver.receive(gateway, tenant, body, request::getHeader);
        return Map.of("received", true, "duplicate", !fresh);
    }
}
