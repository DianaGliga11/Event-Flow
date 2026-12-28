package com.eventflow.eventflow.transaction;

import org.springframework.stereotype.Service;

import javax.sql.XAConnection;
import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import java.util.*;

@Service
public class TransactionRecoveryService {
    private final TransactionLog transactionLog;
    private final XaConnectionProvider xaConnectionProvider;

    public TransactionRecoveryService(TransactionLog transactionLog, XaConnectionProvider xaConnectionProvider) {
        this.transactionLog = transactionLog;
        this.xaConnectionProvider = xaConnectionProvider;
    }

    public synchronized void recoverPendingTransaction() throws Exception {
        System.out.println("[RECOVERY] Starting XA recovery...");

        List<TransactionLog.Entry> entries = transactionLog.readAll();

        Map<Long, TransactionLog.Entry> latestEntries = new LinkedHashMap<>();

        for (TransactionLog.Entry entry : entries) {
            latestEntries.put(entry.transactionId(), entry);
        }

        int recoveredCount = 0;

        for(TransactionLog.Entry entry : latestEntries.values()) {
            if(entry.status() == TransactionLogStatus.COMPLETED){
                continue;
            }
            System.out.println("[RECOVERY] Processing transaction " + entry.transactionId() + " with status " + entry.status());
            recoverTransaction(entry);
            recoveredCount++;
        }

        System.out.println("[RECOVERY] Recovery finished. Processed transactions: " + recoveredCount);
    }

    private void recoverTransaction(TransactionLog.Entry entry) throws Exception {
        long transactionId = entry.transactionId();

        XAConnection postgresXA = null;
        XAConnection mysqlXA = null;

        try{
            postgresXA = xaConnectionProvider.openPostgresConnection();
            mysqlXA = xaConnectionProvider.openMysqlConnection();

            XAResource postgresResource = postgresXA.getXAResource();
            XAResource mysqlResource = mysqlXA.getXAResource();

            List<Xid> postgresBranches = recoverBranches(postgresResource);
            List<Xid> mysqlBranches = recoverBranches(mysqlResource);

            boolean commitDecision =
                    entry.status() == TransactionLogStatus.COMMIT_DECIDED;

            if (commitDecision) {

                System.out.println(
                        "[RECOVERY] Completing COMMIT for transaction "
                        + transactionId
                );

                commitIfFound(
                        postgresResource,
                        postgresBranches,
                        entry.postgresXid()
                );

                commitIfFound(
                        mysqlResource,
                        mysqlBranches,
                        entry.mysqlXid()
                );

            } else {

                // STARTED and PREPARED without a durable COMMIT decision
                // follow the presumed-abort rule.

                if (entry.status() != TransactionLogStatus.ABORT_DECIDED) {
                    transactionLog.append(
                            transactionId,
                            TransactionLogStatus.ABORT_DECIDED,
                            entry.postgresXid(),
                            entry.mysqlXid()
                    );
                }

                System.out.println(
                        "[RECOVERY] Rolling back transaction "
                        + transactionId
                );

                rollbackIfFound(
                        postgresResource,
                        postgresBranches,
                        entry.postgresXid()
                );

                rollbackIfFound(
                        mysqlResource,
                        mysqlBranches,
                        entry.mysqlXid()
                );
            }

            transactionLog.append(
                    transactionId,
                    TransactionLogStatus.COMPLETED,
                    entry.postgresXid(),
                    entry.mysqlXid()
            );

            System.out.println(
                    "[RECOVERY] Transaction "
                    + transactionId
                    + " successfully recovered."
            );

        } finally {

            closeQuietly(mysqlXA);
            closeQuietly(postgresXA);
        }
    }

    private List<Xid> recoverBranches(
            XAResource resource
    ) throws XAException {

        List<Xid> recovered = new ArrayList<>();

        boolean scanStarted = false;

        try {
            int flag = XAResource.TMSTARTRSCAN;
            scanStarted = true;

            while (true) {

                Xid[] batch = resource.recover(flag);

                if (batch == null || batch.length == 0) {
                    break;
                }

                recovered.addAll(Arrays.asList(batch));

                flag = XAResource.TMNOFLAGS;
            }

            return recovered;

        } finally {

            if (scanStarted) {
                resource.recover(XAResource.TMENDRSCAN);
            }
        }
    }

    private void commitIfFound(
            XAResource resource,
            List<Xid> recoveredBranches,
            Xid expectedXid
    ) throws XAException {

        Xid recoveredXid = findBranch(recoveredBranches, expectedXid);

        if (recoveredXid != null) {
            resource.commit(recoveredXid, false);

            System.out.println(
                    "[RECOVERY] XA branch committed: "
                    + recoveredXid.getFormatId()
            );
        } else {
            System.out.println(
                    "[RECOVERY] XA branch not found; it may already be completed."
            );
        }
    }

    private void rollbackIfFound(
            XAResource resource,
            List<Xid> recoveredBranches,
            Xid expectedXid
    ) throws XAException {

        Xid recoveredXid = findBranch(recoveredBranches, expectedXid);

        if (recoveredXid != null) {
            resource.rollback(recoveredXid);

            System.out.println(
                    "[RECOVERY] XA branch rolled back: "
                    + recoveredXid.getFormatId()
            );
        } else {
            System.out.println(
                    "[RECOVERY] No prepared XA branch found."
            );
        }
    }

    private Xid findBranch(
            List<Xid> branches,
            Xid expectedXid
    ) {

        for (Xid branch : branches) {

            if (sameXid(branch, expectedXid)) {
                return branch;
            }
        }

        return null;
    }

    private boolean sameXid(Xid first, Xid second) {

        return first.getFormatId() == second.getFormatId()
               && Arrays.equals(
                first.getGlobalTransactionId(),
                second.getGlobalTransactionId()
        )
               && Arrays.equals(
                first.getBranchQualifier(),
                second.getBranchQualifier()
        );
    }

    private void closeQuietly(XAConnection connection) {

        if (connection != null) {
            try {
                connection.close();
            } catch (Exception exception) {
                System.err.println(
                        "[RECOVERY] Could not close XA connection: "
                        + exception.getMessage()
                );
            }
        }
    }
}
