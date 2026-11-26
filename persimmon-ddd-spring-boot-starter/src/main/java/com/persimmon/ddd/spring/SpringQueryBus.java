package com.persimmon.ddd.spring;

import com.persimmon.ddd.application.Query;
import com.persimmon.ddd.application.QueryBus;
import com.persimmon.ddd.application.QueryHandler;
import com.persimmon.ddd.application.SimpleQueryBus;
import java.util.function.Consumer;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;

/**
 * A {@link SimpleQueryBus} filled from the context's handler beans once all singletons exist. A
 * {@code check} runs on each query before its handler and rejects it by throwing; the starter's is
 * Bean Validation, when a {@code Validator} is present.
 */
public class SpringQueryBus implements QueryBus, SmartInitializingSingleton {
  private final ConfigurableListableBeanFactory beanFactory;
  private final Consumer<Object> check;
  private volatile SimpleQueryBus delegate;

  public SpringQueryBus(ConfigurableListableBeanFactory beanFactory) {
    this(beanFactory, query -> {});
  }

  public SpringQueryBus(ConfigurableListableBeanFactory beanFactory, Consumer<Object> check) {
    this.beanFactory = beanFactory;
    this.check = check;
  }

  @Override
  public void afterSingletonsInstantiated() {
    delegate();
  }

  @Override
  public <R> R ask(Query<R> query) {
    check.accept(query);
    return delegate().ask(query);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private SimpleQueryBus delegate() {
    SimpleQueryBus bus = delegate;
    if (bus == null) {
      synchronized (this) {
        bus = delegate;
        if (bus == null) {
          SimpleQueryBus built = new SimpleQueryBus();
          Handlers.forEach(beanFactory, QueryHandler.class, built::register);
          bus = built;
          delegate = bus;
        }
      }
    }
    return bus;
  }
}
