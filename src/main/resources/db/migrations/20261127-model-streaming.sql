-- Apply before starting the stream-capable application.
SET @streaming_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='model_request' AND column_name='streaming'),
  'SELECT 1',
  'ALTER TABLE model_request ADD COLUMN streaming BOOLEAN NOT NULL DEFAULT FALSE, ADD COLUMN request_fingerprint CHAR(64) NULL, ADD COLUMN provider_response_id VARCHAR(255) NULL, ADD COLUMN stream_deadline_at DATETIME(6) NULL, ADD INDEX idx_model_request_stream_deadline (status, streaming, stream_deadline_at)');
PREPARE streaming_stmt FROM @streaming_ddl;
EXECUTE streaming_stmt;
DEALLOCATE PREPARE streaming_stmt;
