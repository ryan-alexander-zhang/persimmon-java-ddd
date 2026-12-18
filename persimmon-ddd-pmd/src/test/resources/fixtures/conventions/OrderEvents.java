package com.example.shop.billing.adapter;

class OrderEvents {
  @EventListener
  void on(EventEnvelope<OrderPlaced> placed) {
    try {
      bills.open(placed.event());
    } catch (IllegalStateException ignored) {
      log.warn("not opened");
    }
  }

  @EventListener
  void again(EventEnvelope<OrderPlaced> placed) {
    try {
      bills.open(placed.event());
    } catch (IllegalStateException failed) {
      throw new RetryLater(failed);
    }
  }
}
