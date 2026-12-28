package com.eventflow.eventflow.transaction;

import java.sql.Connection;

@FunctionalInterface
public interface DistributedWork {
    void execute(
            Connection postgresConnection,
            Connection mysqlConnection
    ) throws Exception;
}
