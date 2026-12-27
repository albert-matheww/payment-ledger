package io.paymentledger.common;

import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Explicit transactions. Using a template instead of {@code @Transactional}
 * makes each transaction's start and end visible, and avoids the trap where a
 * method calling another method on the same object skips the annotation.
 */
@Component
public class Tx {
    private final TransactionTemplate template;
    private final JdbcClient jdbc;

    public Tx(PlatformTransactionManager manager, JdbcClient jdbc) {
        this.template = new TransactionTemplate(manager);
        this.jdbc = jdbc;
    }

    public <T> T run(Supplier<T> work) {
        return template.execute(status -> work.get());
    }

    /** A transaction that can see only this company's rows. */
    public <T> T forTenant(UUID tenant, Supplier<T> work) {
        return run(() -> {
            select(tenant);
            return work.get();
        });
    }

    /** Chooses the company for the rest of the current transaction. */
    public void select(UUID tenant) {
        jdbc.sql("SELECT set_config('app.tenant_id', :tenant, true)")
                .param("tenant", tenant.toString())
                .query(String.class)
                .single();
    }
}
