package com.stocksim.common;

public class BookingInvariantException extends BizException {

    public BookingInvariantException(String message) {
        super(ErrorCode.SYSTEM_BUSY, message);
    }
}
