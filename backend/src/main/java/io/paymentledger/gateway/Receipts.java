package io.paymentledger.gateway;

import java.util.UUID;

/** Our ids, shortened to fit a gateway's 40-character receipt field. */
public final class Receipts {
    private Receipts() {
    }

    public static String of(UUID id) {
        return id.toString().replace("-", "");
    }

    /** Null for receipts we did not issue, such as a refund made by hand. */
    public static UUID read(String receipt) {
        if (receipt == null || !receipt.matches("[0-9a-f]{32}")) {
            return null;
        }
        return UUID.fromString(receipt.replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5"));
    }
}
