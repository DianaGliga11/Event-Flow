package com.eventflow.eventflow.purchase;

public record CancelTicketRequest(long ticketId, long orderId, long seatId) {
}