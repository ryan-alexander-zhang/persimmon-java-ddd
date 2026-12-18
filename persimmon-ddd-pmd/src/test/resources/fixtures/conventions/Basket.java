package com.example.shop.ordering.domain;

import java.util.List;
import java.util.Map;

public record Basket(String id, List<String> lines) {}

record Kept(List<String> lines) {
  Kept {
    lines = List.copyOf(lines);
  }
}

record Prices(Map<String, Long> byItem) {
  Prices(Map<String, Long> byItem) {
    this.byItem = Map.copyOf(byItem);
  }
}

record NoCollection(String id, long amount) {}

class Holder {
  private record Checked(List<String> lines) {}
}
