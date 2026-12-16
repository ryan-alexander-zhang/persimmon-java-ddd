package com.persimmon.ddd.callingservices.notification;

import com.persimmon.ddd.callingservices.CallingService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** A handler of the notification context, under the same path prefix as billing's. */
@RestController
public class NotificationController {
  /** Rendered by /error, a handler of the deployable's, which this context's sender may not call. */
  @GetMapping("/creators/c-1/teapot")
  public void teapot(HttpServletResponse response) throws IOException {
    response.sendError(418);
  }

  @GetMapping("/creators/c-1/sender")
  public String sender(HttpServletRequest request) {
    return CallingService.of(request).name();
  }

  @GetMapping("/creators/c-1/notices")
  public String notices(CallingService caller) {
    return caller.name() + " creator=" + caller.acting("x-acting-creator").orElse("-")
        + " ops=" + caller.acting("X-Acting-Ops-User").orElse("-")
        + " other=" + caller.acting("X-Other").orElse("-");
  }
}
