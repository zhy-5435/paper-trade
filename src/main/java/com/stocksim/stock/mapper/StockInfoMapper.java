package com.stocksim.stock.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.stock.entity.StockInfo;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface StockInfoMapper extends BaseMapper<StockInfo> {

    @Select("SELECT status FROM stock_info WHERE stock_code = #{stockCode} AND deleted = 0")
    Integer selectStatusByCode(@Param("stockCode") String stockCode);

    @Select("SELECT stock_code AS stockCode, status FROM stock_info WHERE deleted = 0")
    List<StockInfo> selectAllStatuses();
}
