
package com.eventflow.eventflow.transaction;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class TransactionRecoveryRunner implements ApplicationRunner {

    private final TransactionRecoveryService recoveryService;

    public TransactionRecoveryRunner(
            TransactionRecoveryService recoveryService
    ) {
        this.recoveryService = recoveryService;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {

        System.out.println();
        System.out.println("========================================");
        System.out.println("[STARTUP] EVENTFLOW RECOVERY");
        System.out.println("========================================");

        recoveryService.recoverPendingTransaction();

        System.out.println("========================================");
        System.out.println("[STARTUP] RECOVERY COMPLETED");
        System.out.println("========================================");
        System.out.println();
    }
}
