package io.paymentledger.gateway;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

import com.fasterxml.jackson.annotation.JsonProperty;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

import io.paymentledger.common.Crypto;

/** Razorpay, in test mode only. */
@Component
@ConditionalOnExpression("!'${app.razorpay.key-id:}'.isEmpty()")
class RazorpayGateway implements PaymentGateway {

    private record Order(String id) {
    }

    private record OrderPayments(List<PaymentEntity> items) {
    }

    private record PaymentEntity(String id, @JsonProperty("order_id") String orderId, Long amount, String status,
            @JsonProperty("error_description") String errorDescription) {
    }

    private record Wrapper(PaymentEntity entity) {
    }

    private record Payload(Wrapper payment) {
    }

    private record Webhook(String event, Payload payload) {
    }

    private final JsonMapper json;
    private final String keyId;
    private final String keySecret;
    private final RestClient http;

    RazorpayGateway(JsonMapper json,
            @Value("${app.razorpay.key-id}") String keyId,
            @Value("${app.razorpay.key-secret}") String keySecret,
            @Value("${app.razorpay.base-url}") String baseUrl) {
        if (!keyId.startsWith("rzp_test_")) {
            throw new IllegalStateException("Only Razorpay test keys are accepted: they start with rzp_test_");
        }
        this.json = json;
        this.keyId = keyId;
        this.keySecret = keySecret;

        var requests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        requests.setReadTimeout(Duration.ofSeconds(10));
        this.http = RestClient.builder()
                .requestFactory(requests)
                .baseUrl(baseUrl)
                .defaultHeaders(headers -> headers.setBasicAuth(keyId, keySecret))
                .build();
    }

    @Override
    public String name() {
        return "razorpay";
    }

    @Override
    public String createOrder(UUID tenant, UUID paymentId, long amount) {
        String request = json.writeValueAsString(Map.of(
                "amount", amount,
                "currency", "INR",
                // At most 40 characters, and unique for each order.
                "receipt", paymentId.toString().replace("-", "")));
        String response = http.post().uri("/v1/orders")
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(String.class);
        return json.readValue(response, Order.class).id();
    }

    @Override
    public Optional<GatewayEvent> fetchCapture(String orderRef) {
        String response = http.get().uri("/v1/orders/{id}/payments", orderRef).retrieve().body(String.class);
        return json.readValue(response, OrderPayments.class).items().stream()
                .filter(payment -> "captured".equals(payment.status()))
                .findFirst()
                .map(payment -> new GatewayEvent(GatewayEvent.Type.CAPTURED, orderRef, payment.id(),
                        payment.amount(), null));
    }

    @Override
    public boolean signatureMatches(String body, UnaryOperator<String> header, String secret) {
        return Crypto.matches(header.apply("X-Razorpay-Signature"), Crypto.hmacSha256(body, secret));
    }

    @Override
    public String eventId(String body, UnaryOperator<String> header) {
        String id = header.apply("x-razorpay-event-id");
        return id != null ? id : Crypto.sha256(body);
    }

    @Override
    public Optional<GatewayEvent> parse(String body) {
        Webhook webhook = json.readValue(body, Webhook.class);
        GatewayEvent.Type type = switch (String.valueOf(webhook.event())) {
            case "payment.captured" -> GatewayEvent.Type.CAPTURED;
            case "payment.failed" -> GatewayEvent.Type.FAILED;
            default -> null;
        };
        if (type == null) {
            return Optional.empty();
        }
        PaymentEntity payment = webhook.payload().payment().entity();
        return Optional.of(new GatewayEvent(type, payment.orderId(), payment.id(), payment.amount(),
                payment.errorDescription()));
    }

    @Override
    public Optional<String> checkoutKey() {
        return Optional.of(keyId);
    }

    @Override
    public boolean checkoutSignatureMatches(String orderRef, String paymentRef, String signature) {
        return Crypto.matches(signature, Crypto.hmacSha256(orderRef + "|" + paymentRef, keySecret));
    }
}
