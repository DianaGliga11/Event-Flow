package com.eventflow.eventflow.purchase;

public record SwapSeatRequest(long ticketId, long eventId, long oldSeatId, long newSeatId) {}