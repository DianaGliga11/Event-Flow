package com.eventflow.eventflow.transaction;

public enum TransactionLogStatus {
    STARTED,
    PREPARED,
    COMMIT_DECIDED,
    ABORT_DECIDED,
    COMPLETED
}
