package com.persimmon.ddd.spring;

import com.persimmon.ddd.application.Command;
import com.persimmon.ddd.application.CommandContext;
import com.persimmon.ddd.application.CommandInterceptor;
import com.persimmon.ddd.application.IdempotencyKeys;
import com.persimmon.ddd.application.ManagesOwnTransactions;
import com.persimmon.ddd.application.RequestOutcome;
import com.persimmon.ddd.application.UnitOfWork;
import java.util.Optional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Innermost: the handler runs inside one unit of work, except a {@link ManagesOwnTransactions} command's.
 *
 * <p>Around a request's outermost command (the first one on the thread while no other is running), it writes what
 * the request has done into the {@link RequestOutcome}: that the command committed, or that its commit failed after
 * the handler returned, so it may or may not have landed. Under a pending idempotency key it marks the key taken in
 * the command's own transaction, after the handler returns and before the commit, so the mark commits exactly when
 * the command does; a mark that finds the key taken over by another request fails the unit. A {@link
 * ManagesOwnTransactions} outermost command is refused under a pending key, as nothing would mark it.
 */
public class TransactionCommandInterceptor implements CommandInterceptor {
  public static final int ORDER = 200;
  private static final ThreadLocal<Boolean> RUNNING = new ThreadLocal<>();

  private final UnitOfWork unitOfWork;
  private final IdempotencyKeys keys;

  public TransactionCommandInterceptor(UnitOfWork unitOfWork) {
    this(unitOfWork, null);
  }

  /** {@code keys} null where no idempotency store is present: nothing is marked. */
  public TransactionCommandInterceptor(UnitOfWork unitOfWork, IdempotencyKeys keys) {
    this.unitOfWork = unitOfWork;
    this.keys = keys;
  }

  @Override
  public <R> R intercept(Command<R> command, CommandContext context, Invocation<R> invocation) {
    if (RUNNING.get() != null) {
      return run(command, invocation);
    }
    RUNNING.set(Boolean.TRUE);
    try {
      Optional<RequestOutcome> outcome = RequestOutcome.current();
      return outcome.isPresent() ? outermost(command, invocation, outcome.get()) : run(command, invocation);
    } finally {
      RUNNING.remove();
    }
  }

  private <R> R run(Command<R> command, Invocation<R> invocation) {
    return command instanceof ManagesOwnTransactions ? invocation.proceed() : unitOfWork.execute(invocation::proceed);
  }

  private <R> R outermost(Command<R> command, Invocation<R> invocation, RequestOutcome outcome) {
    RequestOutcome.PendingKey key = outcome.pendingKey().orElse(null);
    if (command instanceof ManagesOwnTransactions) {
      if (key != null) {
        throw new IllegalStateException(command.getClass().getSimpleName()
            + " manages its own transactions, so nothing would mark its Idempotency-Key; it cannot run under one");
      }
      return invocation.proceed(); // its transactions are its handler's and do not count
    }
    boolean[] readyToCommit = {false};
    boolean[] committedBySynchronization = {false};
    try {
      R returned = unitOfWork.execute(() -> {
        R result = invocation.proceed();
        if (key != null && keys != null) {
          keys.markTaken(key);
        }
        // afterCommit runs only once the commit has landed, whether this unit began the transaction or joined one.
        // ponytail: a unit that joined a caller's transaction leaves that commit's failure unseen; the caller owns it.
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
          TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              outcome.markCommitted();
            }
          });
          committedBySynchronization[0] = true;
        }
        readyToCommit[0] = true;
        return result;
      });
      if (!committedBySynchronization[0]) {
        outcome.markCommitted(); // a unit of work with no synchronization: its return is its commit
      }
      return returned;
    } catch (RuntimeException | Error failure) {
      if (readyToCommit[0] && !outcome.committed()) {
        outcome.markCommitFailed();
      }
      throw failure;
    }
  }

  @Override
  public int order() {
    return ORDER;
  }
}
