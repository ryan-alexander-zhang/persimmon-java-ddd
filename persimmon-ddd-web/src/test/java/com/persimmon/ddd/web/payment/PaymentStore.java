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

  /** A read its own statement timeout cut, as Spring translates it. */
  @PostMapping("/payment/read-cut")
  public void readCut(@org.springframework.web.bind.annotation.RequestParam(defaultValue = "false") boolean committed) {
    if (committed) com.persimmon.ddd.application.RequestOutcome.current().orElseThrow().markCommitted();
    throw new org.springframework.dao.QueryTimeoutException("cut", new java.sql.SQLTimeoutException("timeout"));
  }

  /** PostgreSQL's "canceling statement due to statement timeout", left untranslated. */
  @PostMapping("/payment/read-cancelled")
  public void readCancelled() {
    throw new org.springframework.dao.DataRetrievalFailureException("read",
        new java.sql.SQLException("canceling statement due to statement timeout", "57014"));
  }

  /** The socket timing out: PgJDBC's I/O error, a connection failure. */
  @PostMapping("/payment/socket-timeout")
  public void socketTimeout() {
    throw new org.springframework.dao.DataAccessResourceFailureException("read",
        new java.sql.SQLException("An I/O error occurred", "08006", new java.net.SocketTimeoutException("Read timed out")));
  }

  /** A full pool. */
  @PostMapping("/payment/pool-full")
  public void poolFull() {
    throw new org.springframework.dao.DataAccessResourceFailureException("pool",
        new java.sql.SQLTransientConnectionException("Connection is not available, request timed out"));
  }
}
