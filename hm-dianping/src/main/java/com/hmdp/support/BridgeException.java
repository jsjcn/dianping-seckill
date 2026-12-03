package com.hmdp.support;

public class BridgeException extends RuntimeException {
    private final String code;
    private final int status;
    public BridgeException(String code,int status) { super(code); this.code=code; this.status=status; }
    public String getCode() { return code; }
    public int getStatus() { return status; }
}
