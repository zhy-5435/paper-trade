package com.stocksim.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.order.entity.OrderStatusLog;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface OrderStatusLogMapper extends BaseMapper<OrderStatusLog> {

    @Insert("<script>INSERT INTO order_status_log "
            + "(id, order_no, from_status, to_status, change_type, operator_id, remark) VALUES "
            + "<foreach collection='logs' item='l' separator=','>"
            + "(#{l.id}, #{l.orderNo}, #{l.fromStatus}, #{l.toStatus}, #{l.changeType}, "
            + "#{l.operatorId}, #{l.remark})"
            + "</foreach></script>")
    int insertBatch(@Param("logs") List<OrderStatusLog> logs);
}
