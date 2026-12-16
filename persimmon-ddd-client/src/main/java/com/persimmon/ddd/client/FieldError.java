package com.persimmon.ddd.client;

/** One field at fault, as persimmon-ddd-web lists it under a problem's {@code errors}. */
public record FieldError(String field, String code, String message) {}
