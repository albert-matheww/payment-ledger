package io.paymentledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

import tools.jackson.databind.json.JsonMapper;

import io.paymentledger.common.Crypto;
import io.paymentledger.sweeper.Sweeper;
import io.paymentledger.webhook.InboxWorker;

/** End to end over HTTP against a real PostgreSQL database. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.workers-enabled=false", "app.admin-key=test-admin-key"})
class PaymentFlowTest {

    record Company(UUID id, String apiKey, String webhookSecret) {
    }

    record Reply(int status, String body) {
    }

    @Value("${local.server.port}")
    int port;

    @Autowired
    InboxWorker inbox;

    @Autowired
    Sweeper sweeper;

    @Autowired
    JsonMapper json;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @Test
    void sameKeyMakesOnePayment() {
        Company company = newCompany();
        Reply first = create(company, "order-1", 10_000);
        Reply again = create(company, "order-1", 10_000);
        Reply changed = create(company, "order-1", 20_000);

        assertThat(first.status()).isEqualTo(201);
        assertThat(again.status()).isEqualTo(200);
        assertThat(id(again)).isEqualTo(id(first));
        assertThat(changed.status()).isEqualTo(409);
    }

    @Test
    void concurrentRepeatsMakeOnePayment() throws Exception {
        Company company = newCompany();
        List<Callable<Reply>> calls = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            calls.add(() -> create(company, "order-1", 10_000));
        }
        List<Reply> replies = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(20)) {
            for (Future<Reply> future : pool.invokeAll(calls)) {
                replies.add(future.get());
            }
        }

        assertThat(replies).allSatisfy(r -> assertThat(r.status()).isIn(200, 201));
        assertThat(replies.stream().filter(r -> r.status() == 201)).hasSize(1);
        assertThat(replies.stream().map(this::id).distinct()).hasSize(1);
    }

    @Test
    void successIsPostedToTheLedger() {
        Company company = newCompany();
        Reply created = create(company, "order-1", 10_000);

        pay(created, "SUCCESS");
        assertThat(status(company, created)).isEqualTo("PENDING"); // stored, not yet applied
        inbox.drain();

        assertThat(status(company, created)).isEqualTo("SUCCEEDED");
        assertThat(balances(company)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "gateway:clearing", 10_000L, "income:fees", 200L, "merchant:shop", 9_800L));
    }

    @Test
    void duplicateWebhooksPostOnce() {
        Company company = newCompany();
        Reply created = create(company, "order-1", 10_000);

        pay(created, "DUPLICATE_WEBHOOK");
        inbox.drain();

        assertThat(status(company, created)).isEqualTo("SUCCEEDED");
        assertThat(balances(company)).containsEntry("gateway:clearing", 10_000L);
    }

    @Test
    void aLateFailureCannotUndoASuccess() {
        Company company = newCompany();
        Reply created = create(company, "order-1", 10_000);

        pay(created, "OUT_OF_ORDER");
        inbox.drain();

        assertThat(status(company, created)).isEqualTo("SUCCEEDED");
    }

    @Test
    void declinedThenExpiredThenPaidLateIsStillRecorded() {
        Company company = newCompany();
        Reply declined = create(company, "order-1", 10_000);
        Reply ignored = create(company, "order-2", 10_000);

        pay(declined, "DECLINE");
        inbox.drain();
        assertThat(status(company, declined)).isEqualTo("PENDING"); // open for a retry

        sweeper.sweep(OffsetDateTime.now().plusHours(1));
        assertThat(status(company, declined)).isEqualTo("FAILED");
        assertThat(status(company, ignored)).isEqualTo("EXPIRED");

        pay(declined, "SUCCESS");
        inbox.drain();
        assertThat(status(company, declined)).isEqualTo("SUCCEEDED");
        assertThat(balances(company)).containsEntry("merchant:shop", 9_800L);
    }

    @Test
    void sweeperFindsAPaymentWhoseWebhookWasLost() {
        Company company = newCompany();
        Reply created = create(company, "order-1", 10_000);

        pay(created, "LOST_WEBHOOK");
        inbox.drain();
        assertThat(status(company, created)).isEqualTo("PENDING");

        sweeper.sweep(OffsetDateTime.now().plusMinutes(2));
        assertThat(status(company, created)).isEqualTo("SUCCEEDED");
    }

    @Test
    void severalWorkersApplyEachEventOnce() throws Exception {
        Company company = newCompany();
        for (int i = 0; i < 20; i++) {
            pay(create(company, "order-" + i, 10_000), "SUCCESS");
        }
        List<Callable<Integer>> workers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            workers.add(inbox::drain);
        }
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (Future<Integer> future : pool.invokeAll(workers)) {
                future.get();
            }
        }

        assertThat(balances(company)).containsEntry("merchant:shop", 20 * 9_800L);
    }

    @Test
    void aWrongAmountIsNotPosted() {
        Company company = newCompany();
        Reply created = create(company, "order-1", 10_000);
        String body = json.writeValueAsString(Map.of("eventId", "evt-wrong", "type", "payment.captured",
                "orderRef", (String) payment(created).get("orderRef"), "paymentRef", "pay-wrong", "amount", 1));

        Reply hook = webhook(company, body, Crypto.hmacSha256(body, company.webhookSecret()));
        inbox.drain();

        assertThat(hook.status()).isEqualTo(200);
        assertThat(status(company, created)).isEqualTo("PENDING");
        assertThat(balances(company)).containsEntry("gateway:clearing", 0L);
    }

    @Test
    void forgedWebhooksAreRefused() {
        Company company = newCompany();
        Company other = newCompany();
        String body = "{\"eventId\":\"evt-1\",\"type\":\"payment.captured\"}";

        assertThat(webhook(company, body, "not-a-signature").status()).isEqualTo(401);
        // Another company's secret is no good either.
        assertThat(webhook(company, body, Crypto.hmacSha256(body, other.webhookSecret())).status()).isEqualTo(401);
    }

    @Test
    void companiesCannotSeeEachOther() {
        Company company = newCompany();
        Company other = newCompany();
        Reply created = create(company, "order-1", 10_000);

        assertThat(get("/v1/payments/" + id(created), other).status()).isEqualTo(404);
        assertThat(balances(other)).doesNotContainKey("merchant:shop");
        assertThat(get("/v1/accounts", new Company(company.id(), "sk_test_wrong", "")).status()).isEqualTo(401);
    }

    // ---- helpers ----

    private Company newCompany() {
        Reply reply = send("POST", "/admin/tenants", "{\"name\":\"Acme\"}", "X-Admin-Key", "test-admin-key");
        assertThat(reply.status()).as(reply.body()).isEqualTo(201);
        Map<?, ?> body = json.readValue(reply.body(), Map.class);
        return new Company(UUID.fromString((String) body.get("tenantId")),
                (String) body.get("apiKey"), (String) body.get("webhookSecret"));
    }

    private Reply create(Company company, String key, long amount) {
        return send("POST", "/v1/payments", "{\"merchant\":\"shop\",\"amount\":" + amount + "}",
                "Authorization", "Bearer " + company.apiKey(), "Idempotency-Key", key);
    }

    private void pay(Reply created, String scenario) {
        Reply reply = send("POST", "/mock-gateway/orders/" + payment(created).get("orderRef") + "/pay",
                "{\"scenario\":\"" + scenario + "\"}");
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
    }

    private Reply webhook(Company company, String body, String signature) {
        return send("POST", "/hooks/mock/" + company.id(), body, "X-Signature", signature);
    }

    private Map<?, ?> payment(Reply reply) {
        Map<?, ?> view = json.readValue(reply.body(), Map.class);
        return (Map<?, ?>) view.get("payment");
    }

    private String id(Reply reply) {
        return (String) payment(reply).get("id");
    }

    private String status(Company company, Reply created) {
        return (String) payment(get("/v1/payments/" + id(created), company)).get("status");
    }

    private Map<String, Long> balances(Company company) {
        List<?> accounts = json.readValue(get("/v1/accounts", company).body(), List.class);
        return accounts.stream()
                .map(a -> (Map<?, ?>) a)
                .collect(Collectors.toMap(a -> (String) a.get("code"), a -> ((Number) a.get("balance")).longValue()));
    }

    private Reply get(String path, Company company) {
        return send("GET", path, null, "Authorization", "Bearer " + company.apiKey());
    }

    private Reply send(String method, String path, String body, String... headers) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), response.body());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
