package com.eventflow.eventflow.purchase;

public record RefundPaymentRequest(long paymentId, long orderId, long ticketId, long seatId) {}