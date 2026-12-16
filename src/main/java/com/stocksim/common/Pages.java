package com.stocksim.common;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

public final class Pages {

    private Pages() {
    }

    public static <T> Page<T> normalize(long page, long size) {
        return new Page<>(Math.max(page, 1), Math.max(1, Math.min(size, 100)));
    }
}
