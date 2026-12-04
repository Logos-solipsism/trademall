package com.trademall.modules.trade.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.modules.trade.entity.RefundItem;
import org.apache.ibatis.annotations.Mapper;

/** 退款明细：只做插入与按退款单号读取，明细行不可变（与 trade_order_item 同一个理由）。 */
@Mapper
public interface RefundItemMapper extends BaseMapper<RefundItem> {
}
