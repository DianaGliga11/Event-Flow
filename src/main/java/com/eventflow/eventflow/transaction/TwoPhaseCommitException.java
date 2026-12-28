package com.eventflow.eventflow.transaction;

public class TwoPhaseCommitException extends RuntimeException {

    private final boolean inDoubt;

    public TwoPhaseCommitException(String message, Throwable cause, boolean inDoubt) {
        super(message, cause);
        this.inDoubt = inDoubt;
    }

    public boolean isInDoubt() {
        return inDoubt;
    }
}