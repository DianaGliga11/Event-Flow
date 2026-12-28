
package com.eventflow.eventflow.transaction;

import org.springframework.stereotype.Service;

import javax.sql.XAConnection;
import javax.transaction.xa.XAResource;
import java.sql.Connection;
import java.sql.PreparedStatement;

@Service
public class XaRecoveryTestService {

    private final XaConnectionProvider xaConnectionProvider;
    private final TransactionManager transactionManager;
    private final TransactionLog transactionLog;

    public XaRecoveryTestService(
            XaConnectionProvider xaConnectionProvider,
            TransactionManager transactionManager,
            TransactionLog transactionLog) {

        this.xaConnectionProvider = xaConnectionProvider;
        this.transactionManager = transactionManager;
        this.transactionLog = transactionLog;
    }

    public long prepareTestTransaction() throws Exception {

        long transactionId =
                transactionManager.beginTransaction().getId();

        SimpleXid postgresXid =
                new SimpleXid(transactionId, "postgres");

        SimpleXid mysqlXid =
                new SimpleXid(transactionId, "mysql");

        XAConnection postgresXA = null;
        XAConnection mysqlXA = null;

        XAResource postgresResource = null;
        XAResource mysqlResource = null;

        boolean postgresStarted = false;
        boolean mysqlStarted = false;

        boolean postgresEnded = false;
        boolean mysqlEnded = false;

        try {
            // Open XA connections
            postgresXA = xaConnectionProvider.openPostgresConnection();
            mysqlXA = xaConnectionProvider.openMysqlConnection();

            postgresResource = postgresXA.getXAResource();
            mysqlResource = mysqlXA.getXAResource();

            Connection postgresConnection = postgresXA.getConnection();
            Connection mysqlConnection = mysqlXA.getConnection();

            // Write STARTED to the transaction log
            transactionLog.append(
                    transactionId,
                    TransactionLogStatus.STARTED,
                    postgresXid,
                    mysqlXid
            );

            // Start both XA branches
            postgresResource.start(postgresXid, XAResource.TMNOFLAGS);
            postgresStarted = true;

            mysqlResource.start(mysqlXid, XAResource.TMNOFLAGS);
            mysqlStarted = true;

            // Insert a test row in PostgreSQL
            try (PreparedStatement statement =
                         postgresConnection.prepareStatement(
                                 "INSERT INTO xa_recovery_test (id, description) VALUES (?, ?)")) {

                statement.setLong(1, transactionId);
                statement.setString(2, "PostgreSQL XA recovery test");
                statement.executeUpdate();
            }

            // Insert a test row in MySQL
            try (PreparedStatement statement =
                         mysqlConnection.prepareStatement(
                                 "INSERT INTO xa_recovery_test (id, description) VALUES (?, ?)")) {

                statement.setLong(1, transactionId);
                statement.setString(2, "MySQL XA recovery test");
                statement.executeUpdate();
            }

            // End both branches
            postgresResource.end(postgresXid, XAResource.TMSUCCESS);
            postgresEnded = true;

            mysqlResource.end(mysqlXid, XAResource.TMSUCCESS);
            mysqlEnded = true;

            // Prepare PostgreSQL branch
            int postgresResult = postgresResource.prepare(postgresXid);

            if (postgresResult != XAResource.XA_OK) {
                throw new IllegalStateException(
                        "PostgreSQL branch did not return XA_OK. Result: "
                        + postgresResult
                );
            }

            // Prepare MySQL branch
            int mysqlResult = mysqlResource.prepare(mysqlXid);

            if (mysqlResult != XAResource.XA_OK) {
                throw new IllegalStateException(
                        "MySQL branch did not return XA_OK. Result: "
                        + mysqlResult
                );
            }

            // Record the durable PREPARED state
            transactionLog.append(
                    transactionId,
                    TransactionLogStatus.PREPARED,
                    postgresXid,
                    mysqlXid
            );

            System.out.println(
                    "[XA TEST] Both branches PREPARED. Transaction ID: "
                    + transactionId
            );

            return transactionId;

        } catch (Exception exception) {

            System.err.println(
                    "[XA TEST] Preparation failed: " + exception.getMessage()
            );

            // Record the abort decision before rolling back
            try {
                transactionLog.append(
                        transactionId,
                        TransactionLogStatus.ABORT_DECIDED,
                        postgresXid,
                        mysqlXid
                );
            } catch (Exception logException) {
                exception.addSuppressed(logException);
            }

            // Roll back any branch that was started
            if (postgresResource != null && postgresStarted) {
                try {
                    if (!postgresEnded) {
                        postgresResource.end(postgresXid, XAResource.TMFAIL);
                    }
                    postgresResource.rollback(postgresXid);
                } catch (Exception rollbackException) {
                    exception.addSuppressed(rollbackException);
                }
            }

            if (mysqlResource != null && mysqlStarted) {
                try {
                    if (!mysqlEnded) {
                        mysqlResource.end(mysqlXid, XAResource.TMFAIL);
                    }
                    mysqlResource.rollback(mysqlXid);
                } catch (Exception rollbackException) {
                    exception.addSuppressed(rollbackException);
                }
            }

            throw exception;

        } finally {

            if (postgresXA != null) {
                try {
                    postgresXA.close();
                } catch (Exception exception) {
                    System.err.println(
                            "[XA TEST] Could not close PostgreSQL connection: "
                            + exception.getMessage()
                    );
                }
            }

            if (mysqlXA != null) {
                try {
                    mysqlXA.close();
                } catch (Exception exception) {
                    System.err.println(
                            "[XA TEST] Could not close MySQL connection: "
                            + exception.getMessage()
                    );
                }
            }
        }
    }
}

