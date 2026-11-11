package com.trademall.common.mq.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.trademall.common.mq.entity.MqConsumeLog;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MqConsumeLogMapper extends BaseMapper<MqConsumeLog> {
}
