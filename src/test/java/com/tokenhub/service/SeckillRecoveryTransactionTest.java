package com.tokenhub.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tokenhub.mapper.*;
import com.tokenhub.messaging.SeckillOrderMessage;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.*;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringJUnitConfig(SeckillRecoveryTransactionTest.Config.class)
class SeckillRecoveryTransactionTest {
    @Configuration
    @EnableTransactionManagement
    @MapperScan("com.tokenhub.mapper")
    static class Config {
        @Bean DataSource dataSource() { return new DriverManagerDataSource("jdbc:h2:mem:recovery;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", ""); }
        @Bean PlatformTransactionManager transactions(DataSource ds) { return new DataSourceTransactionManager(ds); }
        @Bean SqlSessionFactory sqlSessionFactory(DataSource ds) throws Exception {
            var factory = new MybatisSqlSessionFactoryBean(); factory.setDataSource(ds);
            var config = new MybatisConfiguration(); config.setMapUnderscoreToCamelCase(true);
            factory.setConfiguration(config);
            return factory.getObject();
        }
        @Bean StringRedisTemplate redis() { return mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS); }
        @Bean SeckillReservationService recovery(SeckillReservationMapper r, SeckillInventoryMapper i,
                SeckillActivityMapper a, OrderMapper o, LocalMessageMapper m, TokenPackageMapper p) {
            return new SeckillReservationService(r, i, a, o, m, new ObjectMapper(), p);
        }
        @Bean OrderService orderService(TokenPackageMapper p, OrderMapper o, LocalMessageMapper m) {
            return new OrderService(p, o, m, mock(TokenGrantHandler.class));
        }
        @Bean SeckillOrderService creation(StringRedisTemplate r, OrderMapper o,
                LocalMessageMapper m, SeckillReservationMapper records, SeckillReservationService recovery) {
            return new SeckillOrderService(r, o, m, records, recovery);
        }
    }

    @Autowired DataSource dataSource;
    @Autowired SeckillReservationService recovery;
    @Autowired SeckillOrderService creation;
    @Autowired SeckillReservationMapper records;
    @Autowired SeckillInventoryMapper inventory;
    @Autowired OrderMapper orders;
    @Autowired OrderService orderService;
    @Autowired PlatformTransactionManager transactions;
    @Autowired StringRedisTemplate redis;
    private JdbcTemplate jdbc;
    private final SeckillOrderMessage event = new SeckillOrderMessage("r1", 7L, 2L, 3L);

    @BeforeEach void prepare() {
        new ResourceDatabasePopulator(new ClassPathResource("seckill-recovery-schema.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("alter table local_message drop constraint if exists fail_snapshot");
        for (String table : new String[]{"orders", "seckill_reservation", "local_message", "seckill_inventory", "seckill_activity", "token_package"})
            jdbc.update("delete from " + table);
        jdbc.update("insert into seckill_activity values(2,3,9.9,1,?,?,1)",
                Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC).minusHours(1)),
                Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC).plusHours(1)));
        jdbc.update("insert into token_package(id,name,model_code,price,token_amount,status,catalog_version) values(3,'test','original-model',19.9,1000,1,1)");
        reset(redis);
    }

    @Test void reservationAndOutboxFailureRollBackInventoryTogether() {
        jdbc.update("insert into local_message(message_id,event_type,biz_id) values('existing','SECKILL_ORDER','r1')");
        assertThrows(RuntimeException.class, () -> recovery.reserve(event));
        assertEquals(0, count("seckill_reservation"));
        assertEquals(0, count("seckill_inventory"));
    }

    @Test void compensationFencesAlreadyRunningLateCreation() throws Exception {
        recovery.reserve(event);
        blockCompetingTransaction(() -> recovery.compensate("r1"), () -> creation.create(event));
        assertEquals("COMPENSATION_PENDING", records.find("r1").getState());
        assertEquals(0, count("orders"));
        recovery.releaseReservation("r1"); recovery.releaseReservation("r1");
        assertEquals(1, balance());
        creation.create(event);
        assertEquals(0, count("orders"));
    }

    @Test void committedOrderWinsAgainstCompensation() throws Exception {
        recovery.reserve(event);
        blockCompetingTransaction(() -> creation.create(event), () -> recovery.compensate("r1"));
        assertEquals("ORDER_CREATED", records.find("r1").getState());
        assertEquals(1, count("orders")); assertEquals(0, balance());
        assertEquals(0, jdbc.queryForObject("select count(*) from local_message where event_type='SECKILL_RESERVATION_RELEASE'", Integer.class));
    }

    @Test void acceptedReservationKeepsOriginalTermsAfterPackageChanges() {
        recovery.reserve(event);
        jdbc.update("update token_package set status=0, model_code='other', price=99, token_amount=5 where id=3");
        jdbc.update("update seckill_activity set seckill_price=8 where id=2");
        creation.create(event);
        assertEquals("ORDER_CREATED", records.find("r1").getState());
        assertEquals("original-model", jdbc.queryForObject("select model_code from orders", String.class));
        assertEquals(1000L, jdbc.queryForObject("select token_amount from orders", Long.class));
        assertEquals(new java.math.BigDecimal("19.90"), jdbc.queryForObject("select original_price from orders", java.math.BigDecimal.class));
        assertEquals(new java.math.BigDecimal("9.90"), jdbc.queryForObject("select pay_price from orders", java.math.BigDecimal.class));
        assertEquals(0, balance());
    }

    @Test void cancelledReleaseDoesNotDependOnRedisKeysAndRollbackIsRetryable() {
        recovery.reserve(event); creation.create(event);
        String orderNo = records.find("r1").getOrderNo();
        jdbc.update("update orders set status=102");
        jdbc.update("insert into local_message(message_id,event_type,biz_id,status) values('release','SECKILL_STOCK_RELEASE',?,1)", orderNo);
        jdbc.update("delete from local_message where event_type='SECKILL_INVENTORY_SYNC'");
        jdbc.execute("alter table local_message add constraint fail_snapshot check(event_type <> 'SECKILL_INVENTORY_SYNC')");
        assertThrows(RuntimeException.class, () -> recovery.releaseOrder(orderNo));
        assertEquals(0, balance()); assertEquals("ORDER_CREATED", records.find("r1").getState());
        assertNull(jdbc.queryForObject("select stock_released_at from orders", Timestamp.class));
        jdbc.execute("alter table local_message drop constraint fail_snapshot");
        clearInvocations(redis);
        recovery.releaseOrder(orderNo); recovery.releaseOrder(orderNo); recovery.releaseOrder(orderNo);
        assertEquals(1, balance()); assertEquals("RELEASED", records.find("r1").getState());
        assertNotNull(jdbc.queryForObject("select stock_released_at from orders", Timestamp.class));
        assertEquals(3L, jdbc.queryForObject("select version from seckill_inventory", Long.class));
        verifyNoInteractions(redis);
    }

    @Test void deadlineRejectsLatePaymentAndRecoveryReturnsNormalStockOnce() {
        jdbc.update("update token_package set stock=1 where id=3");
        var order = orderService.create(new com.tokenhub.dto.CreateOrderRequest(3L), 7L, "normal");
        var waitPay = com.tokenhub.common.OrderStatus.WAIT_PAY;
        var paid = com.tokenhub.common.OrderStatus.PAID;
        var expired = com.tokenhub.common.OrderStatus.TIMEOUT_CANCELLED;
        assertEquals(0, orders.timeout(order.id(), waitPay, expired));
        assertTrue(orders.expiredUnpaid(0).isEmpty());
        jdbc.update("update orders set pay_deadline_at=timestampadd(SECOND,-1,current_timestamp) where id=?", order.id());
        assertEquals(0, orders.pay(order.id(), 7L, waitPay, paid));

        var job = new OrderRecoveryJob(orders, orderService, new StockReleaseService(orders, orderService, recovery));
        job.recover();
        assertEquals(expired, orders.findById(order.id()).getStatus());
        assertNotNull(jdbc.queryForObject("select stock_released_at from orders where id=?", Timestamp.class, order.id()));
        orderService.releaseStock(order.orderNo());
        job.recover();
        assertEquals(1L, jdbc.queryForObject("select stock from token_package where id=3", Long.class));
        assertEquals(1, jdbc.queryForObject("select count(*) from local_message where event_type='NORMAL_ORDER_STOCK_RELEASE'", Integer.class));
    }

    @Test void staleRedisAdmissionCannotOversellLastDurableUnit() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Boolean> first = pool.submit(() -> { start.await(); return attempt(event); });
            Future<Boolean> second = pool.submit(() -> { start.await(); return attempt(new SeckillOrderMessage("r2", 8L, 2L, 3L)); });
            start.countDown();
            assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertEquals(0, balance()); assertEquals(1, count("seckill_reservation"));
        } finally { pool.shutdownNow(); }
    }

    private boolean attempt(SeckillOrderMessage message) {
        try { recovery.reserve(message); return true; }
        catch (com.tokenhub.common.BusinessException exception) { assertEquals("SECKILL_OUT_OF_STOCK", exception.code()); return false; }
    }

    private void blockCompetingTransaction(Runnable winner, Runnable contender) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Future<?>> future = new java.util.concurrent.atomic.AtomicReference<>();
        try {
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                records.lock("r1"); winner.run();
                future.set(pool.submit(() -> { started.countDown(); contender.run(); }));
                try {
                    assertTrue(started.await(2, TimeUnit.SECONDS));
                    assertThrows(TimeoutException.class, () -> future.get().get(150, TimeUnit.MILLISECONDS));
                } catch (InterruptedException exception) { throw new RuntimeException(exception); }
            });
            future.get().get(5, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
    }

    private int count(String table) { return jdbc.queryForObject("select count(*) from " + table, Integer.class); }
    private long balance() { return inventory.find(2L).availableStock(); }
}
