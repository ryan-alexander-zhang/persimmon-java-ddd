package com.persimmon.ddd.outbox.billing;

import com.persimmon.ddd.application.EventEnvelope;
import com.persimmon.ddd.outbox.OutboxTest;
import org.springframework.context.ApplicationListener;
import org.springframework.context.PayloadApplicationEvent;

/** A plain {@link ApplicationListener}: Spring hands on an {@code Error} it throws as it is, where an {@code @EventListener} method's comes wrapped. */
public class BillingAudit implements ApplicationListener<PayloadApplicationEvent<EventEnvelope<OutboxTest.OrderPlaced>>> {
  public Error failWith;

  @Override
  public void onApplicationEvent(PayloadApplicationEvent<EventEnvelope<OutboxTest.OrderPlaced>> event) {
    if (failWith != null) {
      throw failWith;
    }
  }
}
