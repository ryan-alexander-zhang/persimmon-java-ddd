package com.persimmon.ddd.callingservices.gateway;

import com.persimmon.ddd.callingservices.CallingService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** A handler of the gateway context, listed as unguarded. */
@RestController
public class GatewayController {
  @GetMapping("/gateway/proxies")
  public String proxies() {
    return "proxies";
  }

  @GetMapping("/gateway/caller-from-request")
  public String callerFromRequest(HttpServletRequest request) {
    return CallingService.of(request).name();
  }

  @GetMapping("/gateway/caller")
  public String caller(CallingService caller) {
    return caller.name();
  }
}
