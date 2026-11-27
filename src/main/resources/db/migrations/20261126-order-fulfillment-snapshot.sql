-- Apply to an existing database before deploying the snapshot-aware application.
SET @ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'orders' AND column_name = 'model_code'),
  'SELECT 1',
  'ALTER TABLE orders ADD COLUMN model_code VARCHAR(64) NULL');
PREPARE snapshot_stmt FROM @ddl;
EXECUTE snapshot_stmt;
DEALLOCATE PREPARE snapshot_stmt;

SET @ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'seckill_reservation' AND column_name = 'model_code'),
  'SELECT 1',
  'ALTER TABLE seckill_reservation ADD COLUMN model_code VARCHAR(64) NULL, ADD COLUMN original_price DECIMAL(10,2) NULL, ADD COLUMN pay_price DECIMAL(10,2) NULL, ADD COLUMN token_amount BIGINT NULL');
PREPARE snapshot_stmt FROM @ddl;
EXECUTE snapshot_stmt;
DEALLOCATE PREPARE snapshot_stmt;

-- A purchase ledger establishes the model actually credited for that order.
UPDATE orders o
JOIN token_ledger l ON l.biz_id = CONCAT('TOKEN_GRANT_ORDER_', o.order_no)
  AND l.user_id = o.user_id AND l.type = 'PURCHASE'
SET o.model_code = l.model_code
WHERE o.model_code IS NULL;

-- Review unresolved live orders using original offer data before resuming fulfillment.
SELECT order_no, package_id, status
FROM orders WHERE model_code IS NULL AND status IN (101, 201, 301);
