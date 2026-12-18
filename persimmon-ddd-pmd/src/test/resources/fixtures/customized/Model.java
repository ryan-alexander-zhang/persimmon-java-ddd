package com.example.shop.ordering.model;

import java.util.List;

public record Model(List<String> lines) {
  public Model {
    try {
      Thread.sleep(1);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  public String toString() {
    return "Model";
  }
}
