package io.paymentledger.tenant;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import io.paymentledger.common.Crypto;

/**
 * Works out which company is calling from its API key. The company is never
 * taken from anything else in the request.
 */
@Component
class ApiKeyFilter extends OncePerRequestFilter {
    private final JdbcClient jdbc;

    ApiKeyFilter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // The decoded path, as routing sees it: the raw one lets "/%761/" slip by.
        return !request.getServletPath().startsWith("/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        Optional<UUID> tenant = header != null && header.startsWith("Bearer ")
                ? jdbc.sql("SELECT tenant_id FROM api_keys WHERE key_hash = :hash")
                        .param("hash", Crypto.sha256(header.substring(7)))
                        .query((rs, n) -> rs.getObject(1, UUID.class))
                        .optional()
                : Optional.empty();

        if (tenant.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":\"unauthorized\",\"message\":\"Missing or unknown API key\"}");
            return;
        }
        request.setAttribute("tenantId", tenant.get());
        chain.doFilter(request, response);
    }
}
