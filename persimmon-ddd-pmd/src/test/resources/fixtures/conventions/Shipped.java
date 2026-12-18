package com.example.shop.shipping.api;

import java.util.Set;

public record Shipped(String order, Set<String> parcels) {}
