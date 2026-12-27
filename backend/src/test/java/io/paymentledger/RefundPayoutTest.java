package io.paymentledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/** Money going back out: refunds, payouts and reconciliation. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.workers-enabled=false", "app.admin-key=test-admin-key"})
class RefundPayoutTest extends ApiTest {

    @Test
    void aFullRefundReturnsTheFeeAndBalancesToZero() {
        Company company = newCompany();
        Reply payment = paid(company, "order-1", 10_000);

        Reply refund = refund(company, payment, 10_000, "r-1");
        assertThat(refund.status()).as(refund.body()).isEqualTo(201);
        assertThat(balances(company))
                .containsEntry("merchant:shop", 0L)
                .containsEntry("income:fees", 0L)
                .containsEntry("refunds:pending", 10_000L);

        settle(refund, "SUCCESS");
        assertThat(refundStatus(company, refund)).isEqualTo("PROCESSED");
        assertThat(balances(company))
                .containsEntry("refunds:pending", 0L)
                .containsEntry("gateway:clearing", 0L);
    }

    @Test
    void partialRefundsShareTheFeeExactlyAndCannotExceedThePayment() {
        Company company = newCompany();
        Reply payment = paid(company, "order-1", 10_000);

        assertThat(refund(company, payment, 3_333, "r-1").status()).isEqualTo(201);
        assertThat(refund(company, payment, 3_333, "r-2").status()).isEqualTo(201);
        assertThat(refund(company, payment, 3_334, "r-3").status()).isEqualTo(201);
        assertThat(refund(company, payment, 100, "r-4").status()).isEqualTo(422);

        assertThat(balances(company))
                .containsEntry("merchant:shop", 0L)
                .containsEntry("income:fees", 0L);
    }

    @Test
    void repeatingARefundRequestRefundsOnce() {
        Company company = newCompany();
        Reply payment = paid(company, "order-1", 10_000);

        Reply first = refund(company, payment, 4_000, "r-1");
        Reply again = refund(company, payment, 4_000, "r-1");
        Reply changed = refund(company, payment, 5_000, "r-1");

        assertThat(again.status()).isEqualTo(200);
        assertThat(object(again).get("id")).isEqualTo(object(first).get("id"));
        assertThat(changed.status()).isEqualTo(409);
        assertThat(balances(company)).containsEntry("refunds:pending", 4_000L);
    }

    @Test
    void concurrentRefundsCannotExceedThePayment() throws Exception {
        Company company = newCompany();
        Reply payment = paid(company, "order-1", 10_000);

        List<Reply> replies = together(10, i -> refund(company, payment, 3_000, "r-" + i));

        assertThat(replies.stream().filter(r -> r.status() == 201)).hasSize(3);
        assertThat(replies.stream().filter(r -> r.status() == 422)).hasSize(7);
        assertThat(balances(company)).containsEntry("refunds:pending", 9_000L);
    }

    @Test
    void aFailedRefundGivesTheMoneyBack() {
        Company company = newCompany();
        Reply refund = refund(company, paid(company, "order-1", 10_000), 10_000, "r-1");

        settle(refund, "FAIL");

        assertThat(refundStatus(company, refund)).isEqualTo("FAILED");
        assertThat(balances(company))
                .containsEntry("merchant:shop", 9_800L)
                .containsEntry("income:fees", 200L)
                .containsEntry("refunds:pending", 0L)
                .containsEntry("gateway:clearing", 10_000L);
    }

    @Test
    void theSweeperFindsARefundWhoseWebhookWasLost() {
        Company company = newCompany();
        Reply refund = refund(company, paid(company, "order-1", 10_000), 10_000, "r-1");

        settle(refund, "LOST_WEBHOOK");
        assertThat(refundStatus(company, refund)).isEqualTo("PENDING");

        sweeper.sweepRefunds(OffsetDateTime.now().plusMinutes(2));
        assertThat(refundStatus(company, refund)).isEqualTo("PROCESSED");
    }

    @Test
    void aPayoutWaitsForSettlement() {
        Company company = newCompany();
        paid(company, "order-1", 10_000);

        Reply early = payout(company, "p-1");

        assertThat(early.status()).isEqualTo(422);
        assertThat(object(early).get("error")).isEqualTo("not_settled_yet");
        assertThat(balances(company)).containsEntry("merchant:shop", 9_800L);
    }

    @Test
    void aPayoutTakesTheWholeBalanceAndARefundAfterItIsRefused() {
        Company company = newCompany();
        Reply payment = paid(company, "order-1", 10_000);
        paid(company, "order-2", 10_000);
        settleEverything(company, "day-1");

        Reply payout = payout(company, "p-1");
        assertThat(payout.status()).as(payout.body()).isEqualTo(201);
        assertThat(object(payout).get("amount")).isEqualTo(19_600);
        assertThat(payout(company, "p-1").status()).isEqualTo(200);
        assertThat(payout(company, "p-2").status()).isEqualTo(422);
        assertThat(refund(company, payment, 1_000, "r-1").status()).isEqualTo(422);

        resolve(company, payout, "PROCESSED");
        // All that is left in the bank is our fee.
        assertThat(balances(company))
                .containsEntry("merchant:shop", 0L)
                .containsEntry("payouts:in_transit", 0L)
                .containsEntry("gateway:clearing", 0L)
                .containsEntry("bank:escrow", 400L)
                .containsEntry("income:fees", 400L);
    }

    @Test
    void aRejectedPayoutIsOwedToTheMerchantAgain() {
        Company company = newCompany();
        paid(company, "order-1", 10_000);
        settleEverything(company, "day-1");
        Reply payout = payout(company, "p-1");

        resolve(company, payout, "REJECTED");

        assertThat(balances(company))
                .containsEntry("merchant:shop", 9_800L)
                .containsEntry("payouts:in_transit", 0L)
                .containsEntry("bank:escrow", 10_000L);
    }

    @Test
    void concurrentPayoutsPayOnce() throws Exception {
        Company company = newCompany();
        paid(company, "order-1", 10_000);
        settleEverything(company, "day-1");

        List<Reply> replies = together(8, i -> payout(company, "p-" + i));

        assertThat(replies.stream().filter(r -> r.status() == 201)).hasSize(1);
        assertThat(replies.stream().filter(r -> r.status() == 422)).hasSize(7);
        assertThat(balances(company))
                .containsEntry("merchant:shop", 0L)
                .containsEntry("payouts:in_transit", 9_800L);
    }

    @Test
    void aCleanSettlementReportIsBookedOnce() {
        Company company = newCompany();
        paid(company, "order-1", 10_000);
        paid(company, "order-2", 10_000);
        Map<?, ?> report = gatewayReport(company);

        Map<?, ?> first = object(reconcile(company, "day-1", report));
        Map<?, ?> again = object(reconcile(company, "day-1", report));

        assertThat(first.get("status")).isEqualTo("CLOSED");
        assertThat(first.get("matched")).isEqualTo(2);
        assertThat(again).isEqualTo(first);
        assertThat(balances(company))
                .containsEntry("bank:escrow", 20_000L)
                .containsEntry("gateway:clearing", 0L);
    }

    @Test
    void settlementTakesRefundsOutOfWhatReachesTheBank() {
        Company company = newCompany();
        Reply payment = paid(company, "order-1", 10_000);
        paid(company, "order-2", 10_000);
        settle(refund(company, payment, 4_000, "r-1"), "SUCCESS");

        Map<?, ?> result = object(reconcile(company, "day-1", gatewayReport(company)));

        assertThat(result.get("status")).isEqualTo("CLOSED");
        assertThat(result.get("total")).isEqualTo(16_000);
        assertThat(balances(company))
                .containsEntry("bank:escrow", 16_000L)
                .containsEntry("gateway:clearing", 0L);
        assertThat((List<?>) gatewayReport(company).get("refunds")).isEmpty();
    }

    @Test
    void aMismatchBlocksTheCloseUntilItIsFixed() {
        Company company = newCompany();
        paid(company, "order-1", 10_000);
        Reply missed = create(company, "order-2", 10_000);
        pay(missed, "LOST_WEBHOOK");

        List<Object> wrong = new ArrayList<>();
        for (Object line : (List<?>) gatewayReport(company).get("lines")) {
            Map<Object, Object> copy = new LinkedHashMap<>((Map<?, ?>) line);
            if (!copy.get("orderRef").equals(payment(missed).get("orderRef"))) {
                copy.put("amount", 9_999);
            }
            wrong.add(copy);
        }
        Map<?, ?> blocked = object(reconcile(company, "day-1", Map.of("lines", wrong)));

        assertThat(blocked.get("status")).isEqualTo("BLOCKED");
        assertThat(blocked.toString()).contains("AMOUNT_MISMATCH", "NOT_RECORDED");
        assertThat(balances(company)).doesNotContainKey("bank:escrow");

        sweeper.sweep(OffsetDateTime.now().plusMinutes(2)); // finds the missed payment
        Map<?, ?> closed = object(reconcile(company, "day-1", gatewayReport(company)));

        assertThat(closed.get("status")).isEqualTo("CLOSED");
        assertThat(balances(company)).containsEntry("bank:escrow", 20_000L);
    }

    @Test
    void aRefundMayNotLeaveTooLittleToRefundLater() {
        Company company = newCompany();
        Reply payment = paid(company, "order-1", 150);

        Reply stranding = refund(company, payment, 100, "r-1");
        assertThat(stranding.status()).as(stranding.body()).isEqualTo(422);
        assertThat(stranding.body()).contains("remainder_too_small");
        assertThat(refund(company, payment, 150, "r-2").status()).isEqualTo(201);
    }

    @Test
    void aPaymentShowsWhatHasBeenRefunded() {
        Company company = newCompany();
        Reply payment = paid(company, "order-1", 10_000);
        Reply refund = refund(company, payment, 3_000, "r-1");
        assertThat(refunded(company, payment)).isEqualTo(3_000);

        settle(refund, "FAIL"); // a refund that failed took nothing
        assertThat(refunded(company, payment)).isZero();
        assertThat(get("/v1/payments", company).body()).contains("\"refunded\":0");
    }

    // ---- helpers ----

    private long refunded(Company company, Reply payment) {
        return ((Number) payment(get("/v1/payments/" + id(payment), company)).get("refunded")).longValue();
    }

    private Reply refund(Company company, Reply payment, long amount, String key) {
        return post(company, "/v1/payments/" + id(payment) + "/refunds", "{\"amount\":" + amount + "}", key);
    }

    private void settle(Reply refund, String scenario) {
        Reply reply = send("POST", "/mock-gateway/refunds/" + object(refund).get("gatewayRef") + "/settle",
                "{\"scenario\":\"" + scenario + "\"}");
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        inbox.drain();
    }

    private Object refundStatus(Company company, Reply refund) {
        return object(get("/v1/refunds/" + object(refund).get("id"), company)).get("status");
    }

    private Reply payout(Company company, String key) {
        return post(company, "/v1/payouts", "{\"merchant\":\"shop\"}", key);
    }

    private void resolve(Company company, Reply payout, String result) {
        Reply reply = post(company, "/v1/payouts/" + object(payout).get("id") + "/simulate",
                "{\"result\":\"" + result + "\"}", null);
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
    }

    private Map<?, ?> gatewayReport(Company company) {
        return object(get("/v1/mock-report", company));
    }

    private void settleEverything(Company company, String reportId) {
        assertThat(object(reconcile(company, reportId, gatewayReport(company))).get("status")).isEqualTo("CLOSED");
    }

    private Reply reconcile(Company company, String reportId, Map<?, ?> report) {
        Map<Object, Object> body = new LinkedHashMap<>(report);
        body.put("reportId", reportId);
        Reply reply = post(company, "/v1/reconciliation", json.writeValueAsString(body), null);
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        return reply;
    }

    /** Runs the same kind of call from many threads at once. */
    private List<Reply> together(int count, IntFunction<Reply> call) throws Exception {
        List<Callable<Reply>> calls = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int n = i;
            calls.add(() -> call.apply(n));
        }
        List<Reply> replies = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(count)) {
            for (Future<Reply> future : pool.invokeAll(calls)) {
                replies.add(future.get());
            }
        }
        return replies;
    }
}
