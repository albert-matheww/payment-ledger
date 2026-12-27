package io.paymentledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import io.paymentledger.common.Crypto;

/**
 * The Razorpay adapter against a local stand-in for Razorpay's API, so the
 * tests need no account or network. The made-up keys below open nothing.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.workers-enabled=false", "app.admin-key=test-admin-key",
                "app.razorpay.key-id=rzp_test_example", "app.razorpay.key-secret=example-secret"})
class RazorpayFlowTest extends ApiTest {

    private static final Map<String, Long> ORDERS = new ConcurrentHashMap<>();
    private static final Set<String> PAID = ConcurrentHashMap.newKeySet();
    private static volatile String lastAuthorization;
    private static final HttpServer FAKE_RAZORPAY = startFakeRazorpay();

    @DynamicPropertySource
    static void pointAtTheFake(DynamicPropertyRegistry registry) {
        registry.add("app.razorpay.base-url", () -> "http://127.0.0.1:" + FAKE_RAZORPAY.getAddress().getPort());
    }

    @Test
    void aCapturedWebhookIsPostedOnce() {
        Company company = newCompany("razorpay");
        Reply created = create(company, "order-1", 10_000);
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        String order = (String) payment(created).get("orderRef");
        assertThat(order).startsWith("order_fake_");
        assertThat(lastAuthorization).isEqualTo("Basic " + Base64.getEncoder()
                .encodeToString("rzp_test_example:example-secret".getBytes(StandardCharsets.UTF_8)));

        String body = json.writeValueAsString(Map.of("entity", "event", "event", "payment.captured",
                "payload", Map.of("payment", Map.of("entity", Map.of(
                        "id", "pay_1", "order_id", order, "amount", 10_000, "status", "captured")))));
        String signature = Crypto.hmacSha256(body, company.webhookSecret());
        String eventId = "evt_" + UUID.randomUUID();
        Reply first = hook(company, body, signature, eventId);
        Reply again = hook(company, body, signature, eventId);
        inbox.drain();

        assertThat(first.status()).as(first.body()).isEqualTo(200);
        assertThat(again.body()).contains("\"duplicate\":true");
        assertThat(status(company, created)).isEqualTo("SUCCEEDED");
        assertThat(balances(company)).containsEntry("merchant:shop", 9_800L);
    }

    @Test
    void theBrowsersReplyOnlyMakesUsAskRazorpay() {
        Company company = newCompany("razorpay");
        Reply created = create(company, "order-1", 10_000);
        String order = (String) payment(created).get("orderRef");
        PAID.add(order);
        String path = "/v1/payments/" + id(created) + "/checkout-result";
        String auth = "Bearer " + company.apiKey();

        Reply forged = send("POST", path, "{\"paymentRef\":\"pay_2\",\"signature\":\"forged\"}",
                "Authorization", auth);
        Reply genuine = send("POST", path, "{\"paymentRef\":\"pay_2\",\"signature\":\""
                + Crypto.hmacSha256(order + "|pay_2", "example-secret") + "\"}", "Authorization", auth);

        assertThat(forged.status()).isEqualTo(400);
        assertThat(genuine.status()).isEqualTo(202);
        assertThat(status(company, created)).isEqualTo("PENDING");

        sweeper.sweep(OffsetDateTime.now().plusSeconds(5));
        assertThat(status(company, created)).isEqualTo("SUCCEEDED");
    }

    private Reply hook(Company company, String body, String signature, String eventId) {
        return send("POST", "/hooks/razorpay/" + company.id(), body,
                "X-Razorpay-Signature", signature, "x-razorpay-event-id", eventId);
    }

    private static HttpServer startFakeRazorpay() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/orders", RazorpayFlowTest::answer);
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void answer(HttpExchange exchange) throws IOException {
        lastAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
        String path = exchange.getRequestURI().getPath();
        String reply;
        if (exchange.getRequestMethod().equals("POST")) {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String order = "order_fake_" + UUID.randomUUID().toString().replace("-", "");
            ORDERS.put(order, Long.parseLong(request.replaceAll(".*\"amount\":(\\d+).*", "$1")));
            reply = "{\"id\":\"" + order + "\",\"entity\":\"order\"}";
        } else {
            String order = path.split("/")[3];
            List<String> items = PAID.contains(order)
                    ? List.of("{\"id\":\"pay_failed\",\"status\":\"failed\",\"amount\":" + ORDERS.get(order) + "}",
                            "{\"id\":\"pay_2\",\"status\":\"captured\",\"amount\":" + ORDERS.get(order) + "}")
                    : List.of();
            reply = "{\"entity\":\"collection\",\"items\":[" + String.join(",", items) + "]}";
        }
        byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
