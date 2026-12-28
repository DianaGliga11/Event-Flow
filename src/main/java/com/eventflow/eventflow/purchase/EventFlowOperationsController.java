package com.eventflow.eventflow.purchase;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/operations")
public class EventFlowOperationsController {

    private final EventFlowOperationsService service;

    public EventFlowOperationsController(EventFlowOperationsService service) {
        this.service = service;
    }

    @PostMapping("/cancel-ticket")
    public ResponseEntity<String> cancelTicket(@RequestBody CancelTicketRequest req) {
        return ResponseEntity.ok(service.cancelTicket(req));
    }

    @PostMapping("/swap-seat")
    public ResponseEntity<String> swapSeat(@RequestBody SwapSeatRequest req) {
        return ResponseEntity.ok(service.swapSeat(req));
    }

    @PostMapping("/transfer-ticket")
    public ResponseEntity<String> transferTicket(@RequestBody TransferTicketRequest req) {
        return ResponseEntity.ok(service.transferTicket(req));
    }

    @PostMapping("/refund-payment")
    public ResponseEntity<String> refundPayment(@RequestBody RefundPaymentRequest req) {
        return ResponseEntity.ok(service.refundPayment(req));
    }

    @PostMapping("/update-price")
    public ResponseEntity<String> updatePrice(@RequestBody UpdateEventPriceRequest req) {
        return ResponseEntity.ok(service.updateEventSeatPrice(req));
    }

    @GetMapping("/availability")
    public ResponseEntity availability(
            @RequestParam long eventId,
            @RequestParam long customerId
    ) {
        return ResponseEntity.ok(service.getEventAvailability(eventId, customerId));
    }
}