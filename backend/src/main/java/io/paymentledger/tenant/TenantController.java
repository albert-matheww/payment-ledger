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
import io.paymentledger.gateway.Gateways;

/** Platform administration: adding a company. */
@RestController
class TenantController {
    /** The gateway is "mock" unless "razorpay" is asked for. */
    record NewTenant(@NotBlank @Size(max = 100) String name, String gateway) {
    }

    /** The key and secret are shown once. Only a hash of the key is kept. */
    record CreatedTenant(UUID tenantId, String apiKey, String webhookSecret) {
    }

    private final Tx tx;
    private final JdbcClient jdbc;
    private final Gateways gateways;
    private final String adminKey;

    TenantController(Tx tx, JdbcClient jdbc, Gateways gateways, @Value("${app.admin-key}") String adminKey) {
        this.gateways = gateways;
        this.tx = tx;
        this.jdbc = jdbc;
        this.adminKey = adminKey;
    }

    @PostMapping("/admin/tenants")
    @ResponseStatus(HttpStatus.CREATED)
    CreatedTenant create(@RequestHeader(name = "X-Admin-Key", required = false) String key, @Valid @RequestBody NewTenant body) {
        if (key == null || adminKey.isBlank() || !Crypto.matches(key, adminKey)) {
            throw new ApiError(HttpStatus.UNAUTHORIZED, "unauthorized", "Wrong admin key");
        }
        String gateway = body.gateway() == null ? "mock" : body.gateway();
        gateways.get(gateway); // refuses a gateway that is not set up
        UUID id = UUID.randomUUID();
        CreatedTenant created = new CreatedTenant(id, Crypto.token("sk_test_"), Crypto.token("whsec_"));

        return tx.forTenant(id, () -> {
            jdbc.sql("INSERT INTO tenants (id, name) VALUES (:id, :name)")
                    .param("id", id).param("name", body.name()).update();
            jdbc.sql("INSERT INTO tenant_settings (tenant_id, gateway, webhook_secret) VALUES (:id, :gateway, :secret)")
                    .param("id", id).param("gateway", gateway).param("secret", created.webhookSecret()).update();
            jdbc.sql("INSERT INTO api_keys (key_hash, tenant_id) VALUES (:hash, :id)")
                    .param("hash", Crypto.sha256(created.apiKey())).param("id", id).update();
            jdbc.sql("SELECT open_account('gateway:clearing', 'ASSET')").query(Long.class).single();
            jdbc.sql("SELECT open_account('income:fees', 'INCOME')").query(Long.class).single();
            return created;
        });
    }
}
