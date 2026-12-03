package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.entity.Voucher;
import com.hmdp.mapper.VoucherMapper;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherService;
import com.hmdp.config.SeckillProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.List;
import java.time.ZoneId;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class VoucherServiceImpl extends ServiceImpl<VoucherMapper, Voucher> implements IVoucherService {

    @Resource
    private ISeckillVoucherService seckillVoucherService;
    @Resource
    private JdbcTemplate jdbcTemplate;
    @Resource
    private SeckillProperties seckillProperties;

    @Override
    public Result queryVoucherOfShop(Long shopId) {
        // 查询优惠券信息
        List<Voucher> vouchers = getBaseMapper().queryVoucherOfShop(shopId);
        // 返回结果
        return Result.ok(vouchers);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void addSeckillVoucher(Voucher voucher) {
        if (voucher.getStock() == null || voucher.getStock() <= 0 || voucher.getBeginTime() == null
                || voucher.getEndTime() == null || !voucher.getBeginTime().isBefore(voucher.getEndTime())) {
            throw new IllegalArgumentException("库存必须大于零，且活动结束时间必须晚于开始时间");
        }
        ZoneId zone = ZoneId.of(seckillProperties.getZone());
        voucher.setType(1);
        // 保存优惠券
        if (!save(voucher)) { throw new IllegalStateException("保存优惠券失败"); }
        // 保存秒杀信息
        SeckillVoucher seckillVoucher = new SeckillVoucher();
        seckillVoucher.setVoucherId(voucher.getId());
        seckillVoucher.setStock(voucher.getStock());
        seckillVoucher.setBeginTime(voucher.getBeginTime());
        seckillVoucher.setEndTime(voucher.getEndTime());
        if (!seckillVoucherService.save(seckillVoucher)) { throw new IllegalStateException("保存秒杀信息失败"); }

        // Same DB transaction: the scheduler publishes only committed activities and retries Redis failures.
        jdbcTemplate.update("INSERT INTO tb_seckill_publish(voucher_id,initial_stock,begin_at,end_at,activity_state,redis_synced) " +
                        "VALUES(?,?,?,?,?,0)", voucher.getId(), voucher.getStock(),
                voucher.getBeginTime().atZone(zone).toInstant().toEpochMilli(),
                voucher.getEndTime().atZone(zone).toInstant().toEpochMilli(),
                voucher.getStatus() == null || voucher.getStatus() == 1 ? "ACTIVE" : "INACTIVE");
    }
}
