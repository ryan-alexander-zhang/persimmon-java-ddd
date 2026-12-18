package com.example.shop.ordering.adapter;

@RestController
class OrderController {
  @GetMapping("/orders/{id}")
  ResponseEntity<Order> order(String id) {
    if (id.isBlank()) return ResponseEntity.badRequest().build();
    if (id.length() > 64) return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).build();
    return ResponseEntity.status(HttpStatus.CREATED).body(null);
  }
}
