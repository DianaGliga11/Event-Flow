package com.eventflow.eventflow.purchase;

import java.util.List;

public record MultiPurchaseRequest(long customerId, long eventId, List<Long> seatIds) {}