package io.paymentledger.gateway;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

import com.fasterxml.jackson.annotation.JsonProperty;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

import io.paymentledger.common.Crypto;

/** Razorpay, in test mode only. */
@Component
@ConditionalOnExpression("!'${app.razorpay.key-id:}'.isEmpty()")
class RazorpayGateway implements PaymentGateway {
    private static final Logger log = LoggerFactory.getLogger(RazorpayGateway.class);

    private record Order(String id) {
    }

    private record OrderPayments(List<PaymentEntity> items) {
    }

    private record PaymentEntity(String id, @JsonProperty("order_id") String orderId, Long amount, String status,
            @JsonProperty("error_description") String errorDescription) {
    }

    private record RefundEntity(String id, Long amount, String status, String receipt) {
    }

    private record Refunds(List<RefundEntity> items) {
    }

    private record RefundWrapper(RefundEntity entity) {
    }

    private record Wrapper(PaymentEntity entity) {
    }

    private record Payload(Wrapper payment, RefundWrapper refund) {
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
                "receipt", Receipts.of(paymentId)));
        String response = http.post().uri("/v1/orders")
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(String.class);
        return json.readValue(response, Order.class).id();
    }

    @Override
    public GatewayRefund refund(String paymentRef, UUID refundId, long amount) {
        String receipt = Receipts.of(refundId);
        // Ask first: an earlier attempt may have reached Razorpay already.
        Optional<RefundEntity> found = findRefund(paymentRef, receipt);
        if (found.isEmpty()) {
            try {
                String response = http.post().uri("/v1/payments/{id}/refund", paymentRef)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(json.writeValueAsString(Map.of("amount", amount, "receipt", receipt)))
                        .retrieve()
                        .body(String.class);
                found = Optional.of(json.readValue(response, RefundEntity.class));
            } catch (HttpClientErrorException.BadRequest refused) {
                // Razorpay answered, and the answer is no. Look once more, in
                // case another attempt at this same refund got there first.
                found = findRefund(paymentRef, receipt);
                if (found.isEmpty()) {
                    log.warn("Razorpay refused refund {}: {}", refundId, refused.getResponseBodyAsString());
                    return new GatewayRefund(null, RefundStatus.FAILED);
                }
            }
        }
        RefundEntity refund = found.get();
        RefundStatus status = switch (String.valueOf(refund.status())) {
            case "processed" -> RefundStatus.PROCESSED;
            case "failed" -> RefundStatus.FAILED;
            default -> RefundStatus.PENDING;
        };
        return new GatewayRefund(refund.id(), status);
    }

    private Optional<RefundEntity> findRefund(String paymentRef, String receipt) {
        // Razorpay returns only 10 unless asked for more.
        String response = http.get().uri("/v1/payments/{id}/refunds?count=100", paymentRef)
                .retrieve()
                .body(String.class);
        return json.readValue(response, Refunds.class).items().stream()
                .filter(item -> receipt.equals(item.receipt()))
                .findFirst();
    }

    @Override
    public Optional<GatewayEvent> fetchCapture(String orderRef) {
        String response = http.get().uri("/v1/orders/{id}/payments", orderRef).retrieve().body(String.class);
        return json.readValue(response, OrderPayments.class).items().stream()
                .filter(payment -> "captured".equals(payment.status()))
                .findFirst()
                .map(payment -> GatewayEvent.payment(GatewayEvent.Type.CAPTURED, orderRef, payment.id(),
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
            case "refund.processed" -> GatewayEvent.Type.REFUND_PROCESSED;
            case "refund.failed" -> GatewayEvent.Type.REFUND_FAILED;
            default -> null;
        };
        if (type == null) {
            return Optional.empty();
        }
        if (type == GatewayEvent.Type.REFUND_PROCESSED || type == GatewayEvent.Type.REFUND_FAILED) {
            RefundEntity refund = webhook.payload().refund().entity();
            return Optional.of(GatewayEvent.refund(type, Receipts.read(refund.receipt()), refund.amount()));
        }
        PaymentEntity payment = webhook.payload().payment().entity();
        return Optional.of(GatewayEvent.payment(type, payment.orderId(), payment.id(), payment.amount(),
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
