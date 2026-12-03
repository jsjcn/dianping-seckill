package com.hmdp.service.seckill;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class OrderRequest {
    private long id;
    private long userId;
    private long voucherId;
    private long acceptedAt;
}
