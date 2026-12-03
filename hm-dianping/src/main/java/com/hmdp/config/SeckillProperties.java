package com.hmdp.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "seckill")
public class SeckillProperties {
    private long claimIdleMillis = 60000;
    private long retryBaseMillis = 1000;
    private long retryMaxMillis = 60000;
    private int maxAttempts = 8;
    private long paymentTimeoutMillis = 15 * 60 * 1000;
    private String zone = "Asia/Shanghai";
    /** Fast outbox path after a consumed batch; the scheduled scanner remains the recovery path. */
    private boolean completionFlushEnabled = true;

    /** Bound transaction size; false preserves the original transaction path for comparison. */
    private boolean microbatchEnabled = true;
    private int microbatchSize = 32;
}
