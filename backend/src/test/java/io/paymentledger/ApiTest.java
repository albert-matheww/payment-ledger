package io.paymentledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import tools.jackson.databind.json.JsonMapper;

import io.paymentledger.sweeper.Sweeper;
import io.paymentledger.webhook.InboxWorker;

/** Shared plumbing for tests that drive the API over HTTP. */
abstract class ApiTest {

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

    Company newCompany() {
        return newCompany("mock");
    }

    Company newCompany(String gateway) {
        Reply reply = send("POST", "/admin/tenants", "{\"name\":\"Acme\",\"gateway\":\"" + gateway + "\"}",
                "X-Admin-Key", "test-admin-key");
        assertThat(reply.status()).as(reply.body()).isEqualTo(201);
        Map<?, ?> body = json.readValue(reply.body(), Map.class);
        return new Company(UUID.fromString((String) body.get("tenantId")),
                (String) body.get("apiKey"), (String) body.get("webhookSecret"));
    }

    Reply create(Company company, String key, long amount) {
        return send("POST", "/v1/payments", "{\"merchant\":\"shop\",\"amount\":" + amount + "}",
                "Authorization", "Bearer " + company.apiKey(), "Idempotency-Key", key);
    }

    /** Has the mock gateway act on an order. */
    void pay(Reply created, String scenario) {
        Reply reply = send("POST", "/mock-gateway/orders/" + payment(created).get("orderRef") + "/pay",
                "{\"scenario\":\"" + scenario + "\"}");
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
    }

    /** A payment that has gone through and been posted. */
    Reply paid(Company company, String key, long amount) {
        Reply created = create(company, key, amount);
        pay(created, "SUCCESS");
        inbox.drain();
        return created;
    }

    Reply post(Company company, String path, String body, String key) {
        String auth = "Bearer " + company.apiKey();
        return key == null
                ? send("POST", path, body, "Authorization", auth)
                : send("POST", path, body, "Authorization", auth, "Idempotency-Key", key);
    }

    Map<?, ?> object(Reply reply) {
        return json.readValue(reply.body(), Map.class);
    }

    Map<?, ?> payment(Reply reply) {
        Map<?, ?> view = json.readValue(reply.body(), Map.class);
        return (Map<?, ?>) view.get("payment");
    }

    String id(Reply reply) {
        return (String) payment(reply).get("id");
    }

    String status(Company company, Reply created) {
        return (String) payment(get("/v1/payments/" + id(created), company)).get("status");
    }

    Map<String, Long> balances(Company company) {
        List<?> accounts = json.readValue(get("/v1/accounts", company).body(), List.class);
        return accounts.stream()
                .map(a -> (Map<?, ?>) a)
                .collect(Collectors.toMap(a -> (String) a.get("code"), a -> ((Number) a.get("balance")).longValue()));
    }

    Reply get(String path, Company company) {
        return send("GET", path, null, "Authorization", "Bearer " + company.apiKey());
    }

    Reply send(String method, String path, String body, String... headers) {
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
