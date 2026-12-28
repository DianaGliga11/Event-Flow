package com.eventflow.eventflow.transaction;

import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.concurrent.*;

@RestController
@RequestMapping("/api/tx-monitor")
public class TransactionMonitorController {

    private final TransactionManager transactionManager;
    private final LockManager lockManager;
    private final WaitForGraph waitForGraph;

    public TransactionMonitorController(
            TransactionManager transactionManager,
            LockManager lockManager,
            WaitForGraph waitForGraph
    ) {
        this.transactionManager = transactionManager;
        this.lockManager = lockManager;
        this.waitForGraph = waitForGraph;
    }

    @GetMapping("/wait-for-graph")
    public Map<Long, Set<Long>> getWaitForGraph() {
        return waitForGraph.getGraphSnapshot();
    }

    @GetMapping("/locks/count")
    public int getLockedResourceCount() {
        return lockManager.getLockedResourceCount();
    }

    /**
     * Simulează un deadlock clasic între 2 thread-uri:
     * T1 blochează seats(1) și cere seats(2)
     * T2 blochează seats(2) și cere seats(1)
     */
    @PostMapping("/test/deadlock")
    public Map<String, String> simulateDeadlock() throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch latch = new CountDownLatch(2);
        Map<String, String> results = new ConcurrentHashMap<>();

        executor.submit(() -> {
            Transaction t1 = transactionManager.beginTransaction();
            try {
                lockManager.acquireLock(t1, new LockResource("seats", "1"), LockType.WRITE);
                latch.countDown();
                latch.await();
                lockManager.acquireLock(t1, new LockResource("seats", "2"), LockType.WRITE);
                transactionManager.commitTransaction(t1.getId());
                results.put("T1", "COMMITTED");
            } catch (DeadlockDetectedException e) {
                transactionManager.abortTransaction(t1.getId());
                results.put("T1", "ABORTED (Deadlock victim)");
            } catch (Exception e) {
                transactionManager.abortTransaction(t1.getId());
                results.put("T1", "ERROR: " + e.getMessage());
            } finally {
                lockManager.releaseAllLocks(t1);
            }
        });

        executor.submit(() -> {
            Transaction t2 = transactionManager.beginTransaction();
            try {
                lockManager.acquireLock(t2, new LockResource("seats", "2"), LockType.WRITE);
                latch.countDown();
                latch.await();
                lockManager.acquireLock(t2, new LockResource("seats", "1"), LockType.WRITE);
                transactionManager.commitTransaction(t2.getId());
                results.put("T2", "COMMITTED");
            } catch (DeadlockDetectedException e) {
                transactionManager.abortTransaction(t2.getId());
                results.put("T2", "ABORTED (Deadlock victim)");
            } catch (Exception e) {
                transactionManager.abortTransaction(t2.getId());
                results.put("T2", "ERROR: " + e.getMessage());
            } finally {
                lockManager.releaseAllLocks(t2);
            }
        });

        executor.shutdown();
        executor.awaitTermination(10, TimeUnit.SECONDS);
        return results;
    }
}