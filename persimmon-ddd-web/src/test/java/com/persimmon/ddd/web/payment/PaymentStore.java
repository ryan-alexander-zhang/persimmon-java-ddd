package com.persimmon.ddd.web.payment;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** A controller of the {@code payment} context: the first package under the test application's. */
@RestController
public class PaymentStore {
  @PostMapping("/payment/store-down")
  public void storeDown() {
    throw new DataAccessResourceFailureException("password=secret");
  }
}
