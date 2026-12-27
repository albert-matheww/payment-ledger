package io.paymentledger.gateway;

/** The mock gateway's webhook format. */
record MockEvent(String eventId, String type, String orderRef, String paymentRef, Long amount, String reason,
        String receipt) {
}
