package com.stocksim.match.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.match.dto.OrderDealQty;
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

    /** Q11：重建时一条 GROUP BY 取回未完结单的双侧成交量，替代逐单 N+1 */
    @Select("SELECT x.order_no AS order_no, SUM(x.deal_qty) AS deal_qty FROM ("
            + "SELECT d.buyer_order_no AS order_no, d.deal_qty FROM deal_record d "
            + "JOIN trade_order o ON o.order_no = d.buyer_order_no AND o.status IN (1, 2) AND o.deleted = 0 "
            + "UNION ALL "
            + "SELECT d.seller_order_no AS order_no, d.deal_qty FROM deal_record d "
            + "JOIN trade_order o ON o.order_no = d.seller_order_no AND o.status IN (1, 2) AND o.deleted = 0"
            + ") x GROUP BY x.order_no")
    List<OrderDealQty> selectOpenOrderDealQty();

    @Select("<script>SELECT x.order_no AS order_no, SUM(x.deal_qty) AS deal_qty FROM ("
            + "SELECT buyer_order_no AS order_no, deal_qty FROM deal_record WHERE buyer_order_no IN "
            + "<foreach collection='orderNos' item='orderNo' open='(' separator=',' close=')'>#{orderNo}</foreach> "
            + "UNION ALL "
            + "SELECT seller_order_no AS order_no, deal_qty FROM deal_record WHERE seller_order_no IN "
            + "<foreach collection='orderNos' item='orderNo' open='(' separator=',' close=')'>#{orderNo}</foreach>"
            + ") x GROUP BY x.order_no</script>")
    List<OrderDealQty> selectDealQtyByOrderNos(@Param("orderNos") List<String> orderNos);

    @Select("SELECT COUNT(1) FROM deal_record WHERE deal_no = #{dealNo}")
    int countByDealNo(@Param("dealNo") String dealNo);

    @Select("SELECT * FROM deal_record WHERE deal_no = #{dealNo}")
    DealRecord selectByDealNo(@Param("dealNo") String dealNo);

    @Select("SELECT r.* FROM deal_record r "
            + "WHERE NOT EXISTS (SELECT 1 FROM deal_booking_task t WHERE t.deal_no = r.deal_no) "
            + "ORDER BY r.deal_seq LIMIT #{limit}")
    List<DealRecord> selectWithoutBookingTask(@Param("limit") int limit);
}