package io.paymentledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

import io.paymentledger.common.Crypto;

/** End to end with the mock gateway, against a real PostgreSQL database. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.workers-enabled=false", "app.admin-key=test-admin-key"})
class PaymentFlowTest extends ApiTest {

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

    private void pay(Reply created, String scenario) {
        Reply reply = send("POST", "/mock-gateway/orders/" + payment(created).get("orderRef") + "/pay",
                "{\"scenario\":\"" + scenario + "\"}");
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
    }

    private Reply webhook(Company company, String body, String signature) {
        return send("POST", "/hooks/mock/" + company.id(), body, "X-Signature", signature);
    }
}
