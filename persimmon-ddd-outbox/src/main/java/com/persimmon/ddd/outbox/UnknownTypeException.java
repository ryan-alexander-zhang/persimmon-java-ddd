package com.persimmon.ddd.outbox;

/** This instance has no class for the row's type and version; one of another version of the application may. */
final class UnknownTypeException extends PermanentDispatchException {
  UnknownTypeException(String message) {
    super(message);
  }
}
