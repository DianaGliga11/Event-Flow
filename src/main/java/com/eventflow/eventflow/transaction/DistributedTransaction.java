package com.eventflow.eventflow.transaction;

import javax.sql.XAConnection;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import java.sql.Connection;

public class DistributedTransaction {
    private final long transactionId;

    private final XAConnection postgresXAConnection;
    private final XAConnection mysqlXAConnection;

    private final XAResource postgresXAResource;
    private final XAResource mysqlXAResource;

    private final Connection postgresConnection;
    private final Connection mysqlConnection;

    private final Xid postgresXid;
    private final Xid mysqlXid;

    public DistributedTransaction(
            long transactionId,
            XAConnection postgresXAConnection,
            XAConnection mysqlXAConnection,
            Xid postgresXid,
            Xid mysqlXid
    ) throws Exception {

        this.transactionId = transactionId;
        this.postgresXAConnection = postgresXAConnection;
        this.mysqlXAConnection = mysqlXAConnection;
        this.postgresXid = postgresXid;
        this.mysqlXid = mysqlXid;

        XAResource pgResource;
        XAResource myResource;
        Connection pgConnection;
        Connection myConnection;

        try {
            pgResource = postgresXAConnection.getXAResource();
            myResource = mysqlXAConnection.getXAResource();

            pgConnection = postgresXAConnection.getConnection();
            myConnection = mysqlXAConnection.getConnection();

        } catch (Exception exception) {

            try {
                postgresXAConnection.close();
            } catch (Exception closeException) {
                exception.addSuppressed(closeException);
            }

            try {
                mysqlXAConnection.close();
            } catch (Exception closeException) {
                exception.addSuppressed(closeException);
            }

            throw exception;
        }

        this.postgresXAResource = pgResource;
        this.mysqlXAResource = myResource;
        this.postgresConnection = pgConnection;
        this.mysqlConnection = myConnection;
    }

    public long getTransactionId() {
        return transactionId;
    }

    public Connection getPostgresConnection() {
        return postgresConnection;
    }

    public Connection getMysqlConnection() {
        return mysqlConnection;
    }

    public XAResource getPostgresXAResource() {
        return postgresXAResource;
    }

    public XAResource getMysqlXAResource() {
        return mysqlXAResource;
    }

    public Xid getPostgresXid() {
        return postgresXid;
    }

    public Xid getMysqlXid() {
        return mysqlXid;
    }

    public void close(){
        try {
            postgresXAConnection.close();
        } catch (Exception e) {
            System.err.println("[XA] Failed to close PostgreSQL connection: " + e.getMessage());
        }
        try {
            mysqlXAConnection.close();
        } catch (Exception e) {
            System.err.println("[XA] Failed to close MySQL connection: " + e.getMessage());
        }
    }
}
