package com.eventflow.eventflow.transaction;

import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class TransactionManager {
    private final AtomicLong transactionIdGenerator;

    private final AtomicLong timestampGenerator = new AtomicLong();

    private final ConcurrentMap<Long, Transaction> transactions = new ConcurrentHashMap<>();

    private final LockManager lockManager;

    private final UndoLog undoLog;


    public TransactionManager(
            LockManager lockManager,
            UndoLog undoLog,
            TransactionLog transactionLog
    ) {
        this.lockManager = lockManager;
        this.undoLog = undoLog;

        long lastTransactionId = transactionLog.getMaxTransactionId();

        this.transactionIdGenerator = new AtomicLong(lastTransactionId);

        System.out.println(
                "[TRANSACTION] ID generator initialized. Last ID: "
                + lastTransactionId
        );
    }


    public Transaction beginTransaction() {
        long id = transactionIdGenerator.incrementAndGet();
        long timestamp = timestampGenerator.incrementAndGet();

        Transaction transaction = new Transaction(id, timestamp);
        transactions.put(id, transaction);

        System.out.println("[TRANSACTION] Started: " + timestamp);

        return transaction;
    }

    public Transaction getTransaction(long id) {
        return transactions.get(id);
    }

    public Collection<Transaction> getTransactions() {
        return transactions.values();
    }

    public void commitTransaction(long id){
        Transaction transaction = getExistingTransaction(id);

        undoLog.clear(id);

        transaction.setStatus(TransactionStatus.COMMITTED);

        lockManager.releaseAllLocks(transaction);

        System.out.println("[TRANSACTION] Committed: " + id);
    }

    public void abortTransaction(long id){
        Transaction transaction = getExistingTransaction(id);

        undoLog.rollback(id);

        transaction.setStatus(TransactionStatus.ABORTED);

        lockManager.releaseAllLocks(transaction);

        System.out.println("[TRANSACTION] Aborted: " + id);
    }

    private Transaction getExistingTransaction(long id) {
        Transaction transaction = transactions.get(id);

        if(transaction == null) {
            throw new IllegalArgumentException("Transaction not found " + id);
        }

        return transaction;
    }
}

