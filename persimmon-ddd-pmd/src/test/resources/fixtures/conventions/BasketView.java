package com.example.shop.ordering.application;

import java.util.List;

/** Not a value: a query's answer in the application layer. */
public record BasketView(List<String> lines) {}
