package io.paymentledger.ledger;

import java.util.Arrays;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

/**
 * The only way this application writes to the ledger: through the database
 * functions, inside the caller's transaction.
 */
@Component
public class Ledger {
    /** Positive is a debit, negative a credit. */
    public record Line(String account, long amount) {
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;

    Ledger(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void open(String code, String type) {
        jdbc.sql("SELECT open_account(:code, :type)")
                .param("code", code).param("type", type)
                .query(Long.class).single();
    }

    /** A merchant is never allowed to owe more than it has. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void openMerchant(String merchant) {
        jdbc.sql("SELECT open_account(:code, 'LIABILITY', true)")
                .param("code", merchant(merchant))
                .query(Long.class).single();
    }

    public static String merchant(String merchant) {
        return "merchant:" + merchant;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void post(String key, String kind, String description, Line... lines) {
        List<Line> nonZero = Arrays.stream(lines).filter(line -> line.amount() != 0).toList();
        jdbc.sql("SELECT entry_id FROM post_entry(:key, :kind, :description, CAST(:lines AS jsonb))")
                .param("key", key).param("kind", kind).param("description", description)
                .param("lines", json.writeValueAsString(nonZero))
                .query(Long.class).single();
    }
}
