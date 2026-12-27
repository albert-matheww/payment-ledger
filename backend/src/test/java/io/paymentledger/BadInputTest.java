package io.paymentledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.paymentledger.common.Crypto;

/** Requests nobody meant to send. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.workers-enabled=false", "app.admin-key=test-admin-key"})
class BadInputTest extends ApiTest {

    @Autowired
    JdbcClient jdbc;

    @Test
    void amountsThatAreNotWholePaiseAreRefusedNotRounded() {
        Company company = newCompany();
        for (String amount : List.of("150.75", "\"500\"", "1e3", "true")) {
            Reply reply = post(company, "/v1/payments", "{\"merchant\":\"shop\",\"amount\":" + amount + "}",
                    "key-" + amount.replace("\"", "q"));
            refusedWith(reply, 400);
        }
        assertThat(get("/v1/payments", company).body()).isEqualTo("[]");
    }

    @Test
    void aReportCannotCloseByDroppingAFraction() {
        Company company = newCompany();
        paid(company, "order-1", 10_000);
        String lines = json.writeValueAsString(object(get("/v1/mock-report", company)).get("lines"));
        String wrong = lines.replace("\"amount\":10000", "\"amount\":10000.9");
        assertThat(wrong).isNotEqualTo(lines);

        refusedWith(post(company, "/v1/reconciliation", "{\"reportId\":\"day-1\",\"lines\":" + wrong + "}", null), 400);
        refusedWith(post(company, "/v1/reconciliation", "{\"reportId\":\"day-1\",\"lines\":[null]}", null), 400);
        assertThat(balances(company)).doesNotContainKey("bank:escrow");
    }

    @Test
    void signedButUnreadableWebhooksAreRefused() {
        Company company = newCompany();
        for (String body : List.of("hello", "null", "{\"type\":\"payment.captured\"}", "{\"eventId\":\"\"}")) {
            refusedWith(webhook(company, body), 400);
        }

        // Readable but of no known kind: kept, set aside, and not retried.
        assertThat(webhook(company, "{\"eventId\":\"e-1\"}").status()).isEqualTo(200);
        assertThat(webhook(company, "{\"eventId\":\"e-2\",\"type\":\"order.paid\"}").status()).isEqualTo(200);
        inbox.drain();
        assertThat(jdbc.sql("SELECT outcome FROM webhook_inbox WHERE tenant_id = :tenant ORDER BY id")
                .param("tenant", company.id())
                .query(String.class)
                .list()).containsExactly("IGNORED", "IGNORED");
    }

    @Test
    void everyRefusalHasTheSameShape() {
        Company company = newCompany();
        String auth = "Bearer " + company.apiKey();
        String good = "{\"merchant\":\"shop\",\"amount\":500}";

        refusedWith(send("POST", "/v1/payments", "{", "Authorization", auth, "Idempotency-Key", "a"), 400);
        refusedWith(send("POST", "/v1/payments", good, "Authorization", auth), 400); // no Idempotency-Key
        refusedWith(get("/v1/payments/abc", company), 400);
        refusedWith(get("/v1/nothing", company), 404);
        refusedWith(send("DELETE", "/v1/payments", null, "Authorization", auth), 405);
        refusedWith(send("POST", "/admin/tenants", "{\"name\":\"x\"}"), 401);
    }

    @Test
    void anOddlySpeltAddressStillNeedsAKey() {
        refusedWith(send("GET", "/%761/accounts", null), 401);
        assertThat(send("GET", "/v1;x=1/accounts", null).status()).isIn(400, 401, 404);
    }

    private Reply webhook(Company company, String body) {
        return send("POST", "/hooks/mock/" + company.id(), body,
                "X-Signature", Crypto.hmacSha256(body, company.webhookSecret()));
    }

    private void refusedWith(Reply reply, int status) {
        assertThat(reply.status()).as(reply.body()).isEqualTo(status);
        assertThat(object(reply).keySet().stream().map(String::valueOf))
                .containsExactlyInAnyOrder("error", "message");
    }
}
