package com.tokenhub.entity;

import lombok.Data;
import java.math.BigDecimal;

@Data
public class SeckillReservation {
    private String requestId;
    private Long userId;
    private Long activityId;
    private Long packageId;
    private String modelCode;
    private BigDecimal originalPrice;
    private BigDecimal payPrice;
    private Long tokenAmount;
    private String state;
    private String orderNo;
}
