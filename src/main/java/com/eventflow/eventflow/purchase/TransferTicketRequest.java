package com.eventflow.eventflow.purchase;

public record TransferTicketRequest(long ticketId, long orderId, long newCustomerId) {}