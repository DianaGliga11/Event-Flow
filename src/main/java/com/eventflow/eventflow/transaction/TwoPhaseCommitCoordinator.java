
package com.eventflow.eventflow.transaction;

import org.springframework.stereotype.Component;

import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import java.sql.Connection;

@Component
public class TwoPhaseCommitCoordinator {

    private final TransactionLog transactionLog;

    public TwoPhaseCommitCoordinator(TransactionLog transactionLog) {
        this.transactionLog = transactionLog;
    }

    public void execute(DistributedTransaction transaction,
                        DistributedWork work) {

        long transactionId = transaction.getTransactionId();

        XAResource postgres = transaction.getPostgresXAResource();
        XAResource mysql = transaction.getMysqlXAResource();

        Connection postgresConnection = transaction.getPostgresConnection();
        Connection mysqlConnection = transaction.getMysqlConnection();

        boolean postgresStarted = false;
        boolean mysqlStarted = false;

        boolean postgresEnded = false;
        boolean mysqlEnded = false;

        boolean commitDecisionWritten = false;

        boolean postgresReadOnly = false;
        boolean mysqlReadOnly = false;

        try {
            // 1. Înregistrăm începutul tranzacției.
            transactionLog.append(
                    transactionId,
                    TransactionLogStatus.STARTED,
                    transaction.getPostgresXid(),
                    transaction.getMysqlXid()
            );

            // 2. START pe PostgreSQL și MySQL.
            postgres.start(
                    transaction.getPostgresXid(),
                    XAResource.TMNOFLAGS
            );
            postgresStarted = true;

            mysql.start(
                    transaction.getMysqlXid(),
                    XAResource.TMNOFLAGS
            );
            mysqlStarted = true;

            System.out.println(
                    "[2PC] Transaction " + transactionId + " STARTED"
            );

            // 3. Executăm operațiile SQL.
            work.execute(postgresConnection, mysqlConnection);

            // 4. END pe ambele ramuri.
            postgres.end(
                    transaction.getPostgresXid(),
                    XAResource.TMSUCCESS
            );
            postgresEnded = true;

            mysql.end(
                    transaction.getMysqlXid(),
                    XAResource.TMSUCCESS
            );
            mysqlEnded = true;

            System.out.println(
                    "[2PC] Transaction " + transactionId + " ENDED"
            );

            // 5. PREPARE - prima fază a protocolului.
            int postgresResult = postgres.prepare(
                    transaction.getPostgresXid()
            );

            if (postgresResult != XAResource.XA_OK && postgresResult != XAResource.XA_RDONLY) {
                throw new XAException("Unexpected PostgreSQL PREPARE result: " + postgresResult);
            }
            postgresReadOnly = postgresResult == XAResource.XA_RDONLY;

            int mysqlResult = mysql.prepare(
                    transaction.getMysqlXid()
            );

            if (mysqlResult != XAResource.XA_OK &&
                mysqlResult != XAResource.XA_RDONLY) {
                throw new XAException("Unexpected MySQL PREPARE result: " + mysqlResult);
            }

            mysqlReadOnly = mysqlResult == XAResource.XA_RDONLY;

            System.out.println(
                    "[2PC] Transaction " + transactionId
                    + " PREPARED on both databases"
            );

            // Înregistrăm rezultatul fazei PREPARE.
            transactionLog.append(
                    transactionId,
                    TransactionLogStatus.PREPARED,
                    transaction.getPostgresXid(),
                    transaction.getMysqlXid()
            );

            // 6. Decizia COMMIT trebuie salvată pe disc
            // înainte de confirmarea oricărei ramuri.
            transactionLog.append(
                    transactionId,
                    TransactionLogStatus.COMMIT_DECIDED,
                    transaction.getPostgresXid(),
                    transaction.getMysqlXid()
            );

            commitDecisionWritten = true;

            System.out.println(
                    "[2PC] Transaction " + transactionId
                    + " COMMIT DECIDED"
            );

            // 7. A doua fază - COMMIT.
            if (!postgresReadOnly) {
                postgres.commit(
                        transaction.getPostgresXid(),
                        false
                );
            }

            if (!mysqlReadOnly) {
                mysql.commit(
                        transaction.getMysqlXid(),
                        false
                );
            }

            // 8. Înregistrăm finalizarea.
            transactionLog.append(
                    transactionId,
                    TransactionLogStatus.COMPLETED,
                    transaction.getPostgresXid(),
                    transaction.getMysqlXid()
            );

            System.out.println(
                    "[2PC] Transaction " + transactionId
                    + " COMMITTED successfully"
            );

        } catch (Exception exception) {

            if (commitDecisionWritten) {
                // Nu facem rollback după o decizie COMMIT durabilă.
                // Recuperarea va finaliza ramurile rămase.
                throw new TwoPhaseCommitException(
                        "Transaction " + transactionId
                        + " has an in-doubt COMMIT decision. "
                        + "Recovery is required.",
                        exception,
                        true
                );
            }

            // Eroarea a apărut înainte de decizia COMMIT.
            // Încercăm să înregistrăm decizia ABORT.
            // Eroarea a apărut înainte de decizia COMMIT.
            boolean abortDecisionWritten = false;

            try {
                transactionLog.append(
                        transactionId,
                        TransactionLogStatus.ABORT_DECIDED,
                        transaction.getPostgresXid(),
                        transaction.getMysqlXid()
                );

                abortDecisionWritten = true;

            } catch (Exception logException) {
                exception.addSuppressed(logException);

                System.err.println(
                        "[2PC] Could not persist ABORT decision: "
                        + logException.getMessage()
                );
            }
            // Dacă o ramură este încă activă, o încheiem cu TMFAIL.
            if (postgresStarted && !postgresEnded) {
                try {
                    postgres.end(
                            transaction.getPostgresXid(),
                            XAResource.TMFAIL
                    );
                } catch (XAException endException) {
                    exception.addSuppressed(endException);
                }
            }

            if (mysqlStarted && !mysqlEnded) {
                try {
                    mysql.end(
                            transaction.getMysqlXid(),
                            XAResource.TMFAIL
                    );
                } catch (XAException endException) {
                    exception.addSuppressed(endException);
                }
            }

            // Anulăm ambele ramuri.
            boolean postgresRolledBack = rollback(
                    postgres,
                    transaction.getPostgresXid(),
                    exception
            );

            boolean mysqlRolledBack = rollback(
                    mysql,
                    transaction.getMysqlXid(),
                    exception
            );

            boolean rollbackCompleted = postgresRolledBack && mysqlRolledBack;

            System.err.println(
                    "[2PC] Transaction " + transactionId
                    + " ABORTED: " + exception.getMessage()
            );

            if (!rollbackCompleted) {
                throw new TwoPhaseCommitException(
                        "Transaction " + transactionId
                        + " could not be fully rolled back. Recovery is required.",
                        exception,
                        true
                );
            }

            throw new TwoPhaseCommitException(
                    "Distributed transaction " + transactionId
                    + " was aborted.",
                    exception,
                    false
            );

        } finally {
            transaction.close();
        }
    }

    private boolean rollback(
            XAResource resource,
            javax.transaction.xa.Xid xid,
            Exception originalException
    ) {
        try {
            resource.rollback(xid);

            System.out.println("[2PC] XA branch rolled back.");

            return true;

        } catch (XAException rollbackException) {

            originalException.addSuppressed(rollbackException);

            System.err.println(
                    "[2PC] Rollback failed: "
                    + rollbackException.getMessage()
            );

            return false;
        }
    }
}
