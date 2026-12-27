package io.paymentledger.gateway;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

class RazorpayGatewayTest {

    @Test
    void liveKeysAreRefused() {
        assertThatThrownBy(() -> new RazorpayGateway(JsonMapper.builder().build(),
                "rzp_live_example", "example-secret", "https://api.razorpay.com"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("test keys");
    }
}
