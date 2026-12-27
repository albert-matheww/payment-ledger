package io.paymentledger.gateway;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import io.paymentledger.common.ApiError;

@Component
public class Gateways {
    private final Map<String, PaymentGateway> byName;

    Gateways(List<PaymentGateway> gateways) {
        this.byName = gateways.stream().collect(Collectors.toMap(PaymentGateway::name, Function.identity()));
    }

    public PaymentGateway get(String name) {
        PaymentGateway gateway = byName.get(name);
        if (gateway == null) {
            throw new ApiError(HttpStatus.NOT_FOUND, "unknown_gateway", "No such gateway");
        }
        return gateway;
    }
}
