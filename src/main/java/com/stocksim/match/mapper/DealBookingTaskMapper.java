package com.stocksim.match.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.match.entity.DealBookingTask;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.Collection;
import java.util.List;

@Mapper
public interface DealBookingTaskMapper extends BaseMapper<DealBookingTask> {

    @Insert("<script>INSERT INTO deal_booking_task "
            + "(id, deal_no, side, order_no, user_id, status, attempt_count, last_error, "
            + "last_attempt_time, create_time, update_time) VALUES "
            + "<foreach collection='tasks' item='t' separator=','>"
            + "(#{t.id}, #{t.dealNo}, #{t.side}, #{t.orderNo}, #{t.userId}, #{t.status}, "
            + "#{t.attemptCount}, #{t.lastError}, #{t.lastAttemptTime}, #{t.createTime}, #{t.updateTime})"
            + "</foreach></script>")
    int insertBatch(@Param("tasks") List<DealBookingTask> tasks);

    @Select("SELECT * FROM deal_booking_task WHERE status = #{status} ORDER BY create_time LIMIT #{limit}")
    List<DealBookingTask> selectByStatus(@Param("status") int status, @Param("limit") int limit);

    @Select("SELECT * FROM deal_booking_task WHERE deal_no = #{dealNo}")
    List<DealBookingTask> selectByDealNo(@Param("dealNo") String dealNo);

    @Select("<script>SELECT * FROM deal_booking_task WHERE deal_no IN "
            + "<foreach collection='dealNos' item='dealNo' open='(' separator=',' close=')'>#{dealNo}</foreach>"
            + "</script>")
    List<DealBookingTask> selectByDealNos(@Param("dealNos") Collection<String> dealNos);

    @Update("UPDATE deal_booking_task SET status = 2 "
            + "WHERE deal_no = #{dealNo} AND side = #{side} AND status <> 2")
    int markBooked(@Param("dealNo") String dealNo, @Param("side") int side);

    @Update("<script>UPDATE deal_booking_task SET status = 2 WHERE status = 1 AND (deal_no, side) IN "
            + "<foreach collection='tasks' item='t' open='(' separator=',' close=')'>"
            + "(#{t.dealNo}, #{t.side})</foreach>"
            + "</script>")
    int markBookedBatch(@Param("tasks") List<DealBookingTask> tasks);

    @Update("UPDATE deal_booking_task SET attempt_count = attempt_count + 1, "
            + "last_error = #{reason}, last_attempt_time = NOW(3) "
            + "WHERE deal_no = #{dealNo} AND side = #{side} AND status = 1")
    int recordFailure(@Param("dealNo") String dealNo, @Param("side") int side, @Param("reason") String reason);

    @Update("UPDATE deal_booking_task SET status = 3, attempt_count = attempt_count + 1, "
            + "last_error = #{reason}, last_attempt_time = NOW(3) "
            + "WHERE deal_no = #{dealNo} AND side = #{side} AND status IN (1, 3)")
    int markFailed(@Param("dealNo") String dealNo, @Param("side") int side, @Param("reason") String reason);

    @Update("UPDATE deal_booking_task SET status = 1, attempt_count = 0, last_error = NULL "
            + "WHERE deal_no = #{dealNo} AND side = #{side} AND status = 3")
    int resetForRetry(@Param("dealNo") String dealNo, @Param("side") int side);
}