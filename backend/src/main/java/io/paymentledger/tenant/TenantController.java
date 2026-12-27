package io.paymentledger.tenant;

import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import io.paymentledger.common.ApiError;
import io.paymentledger.common.Crypto;
import io.paymentledger.common.Tx;

/** Platform administration: adding a company. */
@RestController
class TenantController {
    record NewTenant(@NotBlank @Size(max = 100) String name) {
    }

    /** The key and secret are shown once. Only a hash of the key is kept. */
    record CreatedTenant(UUID tenantId, String apiKey, String webhookSecret) {
    }

    private final Tx tx;
    private final JdbcClient jdbc;
    private final String adminKey;

    TenantController(Tx tx, JdbcClient jdbc, @Value("${app.admin-key}") String adminKey) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.adminKey = adminKey;
    }

    @PostMapping("/admin/tenants")
    @ResponseStatus(HttpStatus.CREATED)
    CreatedTenant create(@RequestHeader("X-Admin-Key") String key, @Valid @RequestBody NewTenant body) {
        if (adminKey.isBlank() || !Crypto.matches(key, adminKey)) {
            throw new ApiError(HttpStatus.UNAUTHORIZED, "unauthorized", "Wrong admin key");
        }
        UUID id = UUID.randomUUID();
        CreatedTenant created = new CreatedTenant(id, Crypto.token("sk_test_"), Crypto.token("whsec_"));

        return tx.forTenant(id, () -> {
            jdbc.sql("INSERT INTO tenants (id, name) VALUES (:id, :name)")
                    .param("id", id).param("name", body.name()).update();
            jdbc.sql("INSERT INTO tenant_settings (tenant_id, webhook_secret) VALUES (:id, :secret)")
                    .param("id", id).param("secret", created.webhookSecret()).update();
            jdbc.sql("INSERT INTO api_keys (key_hash, tenant_id) VALUES (:hash, :id)")
                    .param("hash", Crypto.sha256(created.apiKey())).param("id", id).update();
            jdbc.sql("SELECT open_account('gateway:clearing', 'ASSET')").query(Long.class).single();
            jdbc.sql("SELECT open_account('income:fees', 'INCOME')").query(Long.class).single();
            return created;
        });
    }
}
