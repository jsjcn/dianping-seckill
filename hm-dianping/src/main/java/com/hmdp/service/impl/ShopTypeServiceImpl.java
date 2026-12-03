package com.hmdp.service.impl;

import cn.hutool.json.JSONUtil;
import com.hmdp.dto.Result;
import com.hmdp.entity.ShopType;
import com.hmdp.mapper.ShopTypeMapper;
import com.hmdp.service.IShopTypeService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.List;
import java.util.stream.Collectors;

/**
 * <p>
 *  鏈嶅姟瀹炵幇绫?
 * </p>
 *
 * @author 铏庡摜
 * @since 2021-12-22
 */
@Service
public class ShopTypeServiceImpl extends ServiceImpl<ShopTypeMapper, ShopType> implements IShopTypeService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public Result QueryTypeList() {
        List<String> list = stringRedisTemplate.opsForList().range("shop:list", 0, -1);

        if (!list.isEmpty()) {
            return Result.ok(list);
        }

        List<ShopType> typeList = query().orderByAsc("sort").list();

        if (typeList.isEmpty()) {
            return Result.fail("娌℃湁搴楅摵");
        }

        List<String> jsonList = typeList.stream()
                .map(shopType -> JSONUtil.toJsonStr(shopType))
                .collect(Collectors.toList());

        stringRedisTemplate.opsForList().rightPushAll("shop:type:list", jsonList);


        return Result.ok(typeList);
    }
}
