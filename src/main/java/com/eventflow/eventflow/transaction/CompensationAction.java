package com.eventflow.eventflow.transaction;

@FunctionalInterface
public interface CompensationAction {
    void compensate() throws Exception;
}