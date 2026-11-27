-- Stop old order writers and release consumers before migrating or enabling the new publisher.
SET @ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'orders' AND column_name = 'pay_deadline_at'),
  'SELECT 1',
  'ALTER TABLE orders ADD COLUMN pay_deadline_at DATETIME NULL, ADD COLUMN stock_released_at DATETIME NULL, ADD INDEX idx_order_payment_deadline (status,pay_deadline_at,id), ADD INDEX idx_order_stock_release (status,stock_released_at,id)');
PREPARE recovery_stmt FROM @ddl;
EXECUTE recovery_stmt;
DEALLOCATE PREPARE recovery_stmt;

-- Nullable is the upgrade marker. After stock.release uses broker confirms,
-- SENT alone no longer proves that inventory was restored.
SET @needs_backfill = EXISTS(SELECT 1 FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 'orders'
    AND column_name = 'pay_deadline_at' AND is_nullable = 'YES');

UPDATE orders
SET pay_deadline_at = TIMESTAMPADD(MINUTE,15,created_at)
WHERE @needs_backfill AND pay_deadline_at IS NULL;

-- The old normal-order consumer recorded completion and incremented stock in the same transaction.
UPDATE orders o
JOIN local_message m ON m.biz_id=o.order_no AND m.event_type='NORMAL_ORDER_STOCK_RELEASE' AND m.status=1
SET o.stock_released_at=m.updated_at
WHERE @needs_backfill AND o.order_type='NORMAL' AND o.status IN (102,103) AND o.stock_released_at IS NULL;

UPDATE orders o
JOIN seckill_reservation r ON r.request_id=o.request_id AND r.order_no=o.order_no AND r.state='RELEASED'
SET o.stock_released_at=r.updated_at
WHERE @needs_backfill AND o.order_type='SECKILL' AND o.status IN (102,103) AND o.stock_released_at IS NULL;

SET @ddl = IF(@needs_backfill,
  'ALTER TABLE orders MODIFY COLUMN pay_deadline_at DATETIME NOT NULL',
  'SELECT 1');
PREPARE recovery_stmt FROM @ddl;
EXECUTE recovery_stmt;
DEALLOCATE PREPARE recovery_stmt;
