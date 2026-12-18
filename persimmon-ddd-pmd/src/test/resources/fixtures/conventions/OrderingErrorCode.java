package com.example.shop.ordering.domain;

public enum OrderingErrorCode implements ErrorCode {
  ORDER_NOT_FOUND("ordering.order-not-found", ErrorCategory.NOT_FOUND),
  BAD_FORM("Ordering_BadForm", ErrorCategory.VALIDATION),
  NO_CONTEXT("order-not-found", ErrorCategory.NOT_FOUND);

  OrderingErrorCode(String code, ErrorCategory category) {}
}
