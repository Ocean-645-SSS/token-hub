package com.tokenhub.mapper;

import com.tokenhub.common.OrderStatus;
import com.tokenhub.entity.Order;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Options;

public interface OrderMapper {
    @Select("select id,order_no,package_id,order_type,original_price,pay_price,token_amount,status from orders where user_id=#{userId} order by id desc limit #{size} offset #{offset}")
    java.util.List<Order> listForUser(@Param("userId") long userId, @Param("size") int size, @Param("offset") long offset);

    @Select("select count(*) from orders where user_id=#{userId}")
    long countForUser(@Param("userId") long userId);

    @Options(useGeneratedKeys = true, keyProperty = "id")
    @Insert("insert into orders(order_no,user_id,package_id,model_code,order_type,purchase_key,original_price,pay_price,token_amount,status,pay_deadline_at) values(#{orderNo},#{userId},#{packageId},#{modelCode},#{orderType},#{purchaseKey},#{originalPrice},#{payPrice},#{tokenAmount},#{status},TIMESTAMPADD(MINUTE,15,CURRENT_TIMESTAMP))")
    int insert(Order order);
    @Options(useGeneratedKeys = true, keyProperty = "id")
    @Insert("insert into orders(order_no,user_id,package_id,model_code,order_type,seckill_activity_id,request_id,purchase_key,original_price,pay_price,token_amount,status,pay_deadline_at) values(#{orderNo},#{userId},#{packageId},#{modelCode},#{orderType},#{seckillActivityId},#{requestId},#{purchaseKey},#{originalPrice},#{payPrice},#{tokenAmount},#{status},TIMESTAMPADD(MINUTE,15,CURRENT_TIMESTAMP))") int insertSeckill(Order order);
    @Select("select id,order_no,user_id,package_id,model_code,order_type,seckill_activity_id,request_id,purchase_key,original_price,pay_price,token_amount,status,created_at,paid_at,completed_at,expired_at,updated_at from orders where id=#{id}")
    Order findById(@Param("id") long id);
    @Select("select id,order_no,user_id,package_id,model_code,order_type,seckill_activity_id,request_id,purchase_key,original_price,pay_price,token_amount,status,created_at,paid_at,completed_at,expired_at,updated_at from orders where order_no=#{orderNo}")
    Order findByOrderNo(@Param("orderNo") String orderNo);
    @Select("select id,order_no,user_id,package_id,model_code,order_type,seckill_activity_id,request_id,purchase_key,original_price,pay_price,token_amount,status from orders where request_id=#{requestId}") Order findByRequestId(@Param("requestId") String requestId);
    @Select("select * from orders where user_id=#{userId} and purchase_key=#{purchaseKey}")
    Order findByPurchaseKey(@Param("userId") long userId, @Param("purchaseKey") String purchaseKey);
    @Update("update orders set status=#{to}, updated_at=current_timestamp where id=#{id} and user_id=#{userId} and status=#{from}")
    int transitionForUser(@Param("id") long id, @Param("userId") long userId, @Param("from") OrderStatus from, @Param("to") OrderStatus to);
    @Update("update orders set status=#{to}, paid_at=current_timestamp, updated_at=current_timestamp where id=#{id} and user_id=#{userId} and status=#{from} and model_code is not null and pay_deadline_at > current_timestamp")
    int pay(@Param("id") long id, @Param("userId") long userId, @Param("from") OrderStatus from, @Param("to") OrderStatus to);
    @Update("update orders set status=#{to}, updated_at=current_timestamp where id=#{id} and status=#{from}")
    int transition(@Param("id") long id, @Param("from") OrderStatus from, @Param("to") OrderStatus to);
    @Update("update orders set status=#{to}, completed_at=current_timestamp, updated_at=current_timestamp where id=#{id} and status=#{from}")
    int complete(@Param("id") long id, @Param("from") OrderStatus from, @Param("to") OrderStatus to);
    @Update("update orders set status=#{to}, expired_at=current_timestamp, updated_at=current_timestamp where id=#{id} and status=#{from} and pay_deadline_at <= current_timestamp") int timeout(@Param("id") long id, @Param("from") OrderStatus from, @Param("to") OrderStatus to);
    @Update("update orders set stock_released_at=current_timestamp where id=#{id} and status in (102,103) and stock_released_at is null")
    int markStockReleased(@Param("id") long id);

    @Select("select id,order_no from orders where status=101 and pay_deadline_at <= current_timestamp and id > #{afterId} order by id limit 100")
    java.util.List<Order> expiredUnpaid(@Param("afterId") long afterId);

    @Select("select id,order_no from orders where status in (102,103) and stock_released_at is null and id > #{afterId} order by id limit 100")
    java.util.List<Order> unreleasedCancelled(@Param("afterId") long afterId);
}
