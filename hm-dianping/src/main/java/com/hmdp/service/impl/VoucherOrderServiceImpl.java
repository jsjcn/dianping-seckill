package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.dto.SeckillResult;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.service.seckill.OrderRequest;
import com.hmdp.service.seckill.OrderTransactionService;
import com.hmdp.service.seckill.SeckillRedisStore;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.UserHolder;
import org.springframework.stereotype.Service;

@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {
    private final RedisIdWorker ids;
    private final SeckillRedisStore store;
    private final OrderTransactionService transactions;

    public VoucherOrderServiceImpl(RedisIdWorker ids, SeckillRedisStore store, OrderTransactionService transactions) {
        this.ids = ids;
        this.store = store;
        this.transactions = transactions;
    }

    @Override
    public Result seckillVoucher(Long voucherId) {
        if (voucherId == null || voucherId <= 0) { return Result.fail("优惠券不存在"); }
        long userId = UserHolder.getUser().getId();
        String admission = store.admit(voucherId, userId, ids.nextId("order"));
        if (admission != null && admission.startsWith("ACCEPTED|")) {
            return queryResult(Long.valueOf(admission.substring("ACCEPTED|".length())));
        }
        if ("NOT_STARTED".equals(admission)) { return Result.fail("秒杀尚未开始"); }
        if ("ENDED".equals(admission)) { return Result.fail("秒杀已经结束"); }
        if ("SOLD_OUT".equals(admission)) { return Result.fail("库存不足"); }
        if ("INACTIVE".equals(admission)) { return Result.fail("活动未开放"); }
        return Result.fail("活动暂不可用，请稍后重试");
    }

    @Override
    public Result queryResult(Long orderId) {
        if (orderId == null || orderId <= 0) { return Result.fail("订单不存在"); }
        long userId = UserHolder.getUser().getId();
        SeckillResult result = transactions.result(orderId, userId);
        if (result != null) { return Result.ok(result); }
        OrderRequest request = store.find(orderId);
        if (request == null || request.getUserId() != userId) { return Result.fail("订单不存在"); }
        return Result.ok(new SeckillResult(orderId.toString(), "PROCESSING", null, null));
    }

    @Override
    public Result cancelOrder(Long orderId) {
        if (orderId == null || orderId <= 0) { return Result.fail("订单不存在"); }
        long userId = UserHolder.getUser().getId();
        OrderRequest request = transactions.find(orderId);
        if (request == null) { request = store.find(orderId); }
        if (request == null || request.getUserId() != userId) { return Result.fail("订单不存在"); }
        transactions.cancel(request, false);
        return queryResult(orderId);
    }
}
