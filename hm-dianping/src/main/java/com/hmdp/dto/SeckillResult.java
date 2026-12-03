package com.hmdp.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class SeckillResult {
    // Use a string: generated long IDs exceed JavaScript's safe integer range.
    private String orderId;
    private String state;
    private Integer orderStatus;
    private String reason;
}
