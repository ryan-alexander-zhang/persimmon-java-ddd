package com.example.shop.ordering.infrastructure;

import java.util.ArrayList;
import java.util.List;

final class Defects {
  enum Status { OPEN, CLOSED }

  private int unused;

  String exhaustive(Status status) {
    return switch (status) {
      case OPEN -> "open";
      case CLOSED -> "closed";
      default -> "unknown";
    };
  }

  boolean literalLast(String direction) {
    return direction.equals("ascending");
  }

  ArrayList<String> loose() {
    return new ArrayList<>();
  }

  void swallowed() {
    try {
      Thread.sleep(1);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  int unbraced(int amount) {
    if (amount < 0) return 0;
    return amount;
  }

  List<String> fine() {
    return List.of();
  }
}
