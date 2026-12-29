package com.eventflow.eventflow.purchase;

import java.math.BigDecimal;
import java.util.List;

public record MultiPurchaseResult(
        long orderId,
        long paymentId,
        List<Long> ticketIds,
        BigDecimal totalAmount,
        String status
) {}