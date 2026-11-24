package com.persimmon.ddd.idempotency.payment;

import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** A controller of the {@code payment} context: the first package under the test application's. */
@RestController
public class PaymentMessages {
  @PostMapping("/payment/messages")
  public Map<String, Object> send() {
    return Map.of("sent", true);
  }
}
