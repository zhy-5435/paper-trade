package com.stocksim.stock.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.stocksim.stock.entity.StockInfo;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface StockInfoMapper extends BaseMapper<StockInfo> {

    @Select("SELECT stock_code AS stockCode, status FROM stock_info WHERE deleted = 0")
    List<StockInfo> selectAllStatuses();
}
