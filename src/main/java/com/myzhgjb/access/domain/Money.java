package com.myzhgjb.access.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 金额一律用「分」的 long 表示，避免浮点误差。
 * 只在展示层做一次格式化，前端不再二次换算。
 */
public record Money(long cents) {

    public static Money ofYuan(String yuan) {
        return new Money(new BigDecimal(yuan).movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValue());
    }

    public String toYuan() {
        return BigDecimal.valueOf(cents).movePointLeft(2).setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    public String toDisplay() {
        return "¥" + toYuan();
    }
}
