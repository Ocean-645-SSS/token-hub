package com.tokenhub.service;

import com.tokenhub.entity.Order;
import com.tokenhub.mapper.OrderMapper;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class OrderRecoveryJob {
    private static final Logger log = LoggerFactory.getLogger(OrderRecoveryJob.class);
    private final OrderMapper orders;
    private final OrderService orderService;
    private final StockReleaseService stockRelease;

    public OrderRecoveryJob(OrderMapper orders, OrderService orderService, StockReleaseService stockRelease) {
        this.orders = orders;
        this.orderService = orderService;
        this.stockRelease = stockRelease;
    }

    @Scheduled(fixedDelayString = "${tokenhub.orders.recovery-interval-ms:30000}")
    public void recover() {
        scan("timeout", orders::expiredUnpaid, orderService::timeout);
        scan("stock release", orders::unreleasedCancelled, stockRelease::release);
    }

    private void scan(String action, LongFunction<List<Order>> findBatch, Consumer<String> recoverOrder) {
        long afterId = 0;
        List<Order> batch;
        while (!(batch = findBatch.apply(afterId)).isEmpty()) {
            for (Order order : batch) {
                afterId = order.getId();
                try {
                    recoverOrder.accept(order.getOrderNo());
                } catch (RuntimeException exception) {
                    log.error("order recovery failed action={} orderNo={}", action, order.getOrderNo(), exception);
                }
            }
        }
    }
}
