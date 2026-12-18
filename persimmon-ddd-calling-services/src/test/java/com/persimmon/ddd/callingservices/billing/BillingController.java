package com.persimmon.ddd.callingservices.billing;

import com.persimmon.ddd.callingservices.CallingService;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** A handler of the billing context, which shares its path prefix with no other. */
@RestController
public class BillingController {
  @GetMapping("/creators/c-1/invoices")
  public String invoices(CallingService caller) {
    return caller.name();
  }

  /** The request's principal, as persimmon-ddd-idempotency reads it. */
  @GetMapping("/creators/c-1/principal")
  public String principal(java.security.Principal principal) {
    return principal.getName();
  }

  /** Authenticated otherwise, as a provider's signed notice is; listed as exempt. */
  @PostMapping("/billing-webhook")
  public String webhook() {
    return "webhook";
  }

  /** An exempt path's own refusal, rendered by /error, stays its own. */
  @PostMapping("/billing-webhook/forged")
  public void forged(HttpServletResponse response) throws IOException {
    response.sendError(418);
  }
}
