package com.eventflow.eventflow.purchase;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/purchases")
public class PurchaseController {
    private final TransactionCoordinator transactionCoordinator;

    public PurchaseController(final TransactionCoordinator transactionCoordinator) {
        this.transactionCoordinator = transactionCoordinator;
    }

    @PostMapping
    public ResponseEntity<PurchaseResult> purchaseTicket(@RequestBody PurchaseRequest request){
        PurchaseResult result = transactionCoordinator.purchaseTicket(request);

        return ResponseEntity.ok(result);
    }

    @PostMapping("/multi")
    public ResponseEntity<MultiPurchaseResult> purchaseMultipleTickets(@RequestBody MultiPurchaseRequest request) {
        MultiPurchaseResult result = transactionCoordinator.purchaseMultipleTickets(request);
        return ResponseEntity.ok(result);
    }
}
