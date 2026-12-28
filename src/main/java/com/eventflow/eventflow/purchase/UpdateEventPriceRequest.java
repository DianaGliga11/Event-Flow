package com.eventflow.eventflow.purchase;

import java.math.BigDecimal;

public record UpdateEventPriceRequest(long eventId, BigDecimal newPrice) {}