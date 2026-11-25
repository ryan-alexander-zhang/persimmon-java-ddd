package com.persimmon.ddd.application;

/**
 * Marks a command whose handler opens its own transactions, for one that waits on something slow
 * outside the database (a payment provider) and must hold no connection while it waits. Its handler
 * runs with no unit of work around it, so none is begun and no connection is taken for it; inside a
 * transaction the handler opens, saving, domain events, integration events and scheduling work as in
 * any command's. Sent from inside a caller's transaction, it joins that one: the caller's connection
 * stays held. A lost optimistic lock is never retried by running the handler again; the handler's
 * own transactions decide. Scheduled, it is delivered at least once: the inbox records it only after
 * the handler returns, so a crash in between runs the handler again, which must be idempotent.
 */
public interface ManagesOwnTransactions {}
