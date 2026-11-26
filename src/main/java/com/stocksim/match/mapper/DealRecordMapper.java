package com.stocksim.match.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.match.entity.DealRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface DealRecordMapper extends BaseMapper<DealRecord> {

    @Select("SELECT MAX(deal_seq) FROM deal_record")
    Long selectMaxDealSeq();

    @Select("SELECT COALESCE(SUM(deal_qty), 0) FROM deal_record "
            + "WHERE buyer_order_no = #{orderNo} OR seller_order_no = #{orderNo}")
    long sumDealQtyByOrderNo(@Param("orderNo") String orderNo);

    @Select("SELECT COUNT(1) FROM deal_record WHERE deal_no = #{dealNo}")
    int countByDealNo(@Param("dealNo") String dealNo);

    @Select("SELECT * FROM deal_record WHERE deal_no = #{dealNo}")
    DealRecord selectByDealNo(@Param("dealNo") String dealNo);

    @Select("SELECT r.* FROM deal_record r "
            + "WHERE NOT EXISTS (SELECT 1 FROM deal_booking_task t WHERE t.deal_no = r.deal_no) "
            + "ORDER BY r.deal_seq LIMIT #{limit}")
    List<DealRecord> selectWithoutBookingTask(@Param("limit") int limit);
}