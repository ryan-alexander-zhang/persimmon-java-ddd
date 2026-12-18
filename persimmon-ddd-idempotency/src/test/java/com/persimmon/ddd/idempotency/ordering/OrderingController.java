package com.persimmon.ddd.idempotency.ordering;

import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** A handler of the ordering context, guarded by persimmon-ddd-calling-services; counts the orders it places. */
@RestController
public class OrderingController {
  public final AtomicInteger placed = new AtomicInteger();

  @PostMapping("/orders")
  public String place() {
    return "order-" + placed.incrementAndGet();
  }
}
