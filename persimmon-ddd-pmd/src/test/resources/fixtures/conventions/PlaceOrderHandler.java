package com.example.shop.ordering.application;

public class PlaceOrderHandler implements CommandHandler<PlaceOrder, Void> {
  @Override
  public Void handle(PlaceOrder place, CommandContext context) {
    try {
      orders.save(place.order());
    } catch (DataAccessException failed) {
      log.warn("not saved");
    }
    try {
      orders.save(place.order());
    } catch (ConcurrencyConflictException conflict) {
      throw new IllegalStateException(conflict);
    }
    try {
      orders.save(place.order());
    } catch (RuntimeException failed) {
      throw failed;
    }
    try {
      catalogue.check(place.order());
    } catch (DomainException refused) {
      refusals.record(refused);
    }
    return null;
  }
}
