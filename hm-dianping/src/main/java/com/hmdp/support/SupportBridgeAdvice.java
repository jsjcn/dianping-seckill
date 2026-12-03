package com.hmdp.support;

import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Collections;

@RestControllerAdvice(assignableTypes=SupportBridgeController.class)
@Order(-10)
public class SupportBridgeAdvice {
    @ExceptionHandler(BridgeException.class) public ResponseEntity<?> known(BridgeException error) {
        return ResponseEntity.status(error.getStatus()).body(Collections.singletonMap("code",error.getCode()));
    }
    @ExceptionHandler(Exception.class) public ResponseEntity<?> unknown(Exception error) {
        return ResponseEntity.status(503).body(Collections.singletonMap("code","BUSINESS_UNAVAILABLE"));
    }
}
