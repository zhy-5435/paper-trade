package com.stocksim.stock.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.stock.entity.StockInfo;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface StockInfoMapper extends BaseMapper<StockInfo> {

    @Select("SELECT status FROM stock_info WHERE stock_code = #{stockCode} AND deleted = 0")
    Integer selectStatusByCode(@Param("stockCode") String stockCode);
}