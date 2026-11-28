package com.barofarm.payment.payment.infrastructure.rest;

public class TossRetryableException extends TossPaymentUncertainException {
    public TossRetryableException(Throwable cause) {
        super(cause);
    }
}
