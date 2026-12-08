package com.hibegin.http.server.execption;

public class BadRequestException extends HttpCodeException {

    public BadRequestException(String message) {
        super(message);
    }

    @Override
    public int getCode() {
        return 400;
    }
}
