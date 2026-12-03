package com.hmdp.support.common;

public class SupportException extends RuntimeException {
    private final String code;
    private final int status;
    public SupportException(String code, String message, int status) {
        super(message); this.code = code; this.status = status;
    }
    public String code() { return code; }
    public int status() { return status; }
    public static SupportException conflict(String code, String message) { return new SupportException(code, message, 409); }
    public static SupportException unavailable(String code, String message) { return new SupportException(code, message, 503); }
    public static SupportException forbidden() { return new SupportException("FORBIDDEN", "无权访问这项资料", 403); }
}
