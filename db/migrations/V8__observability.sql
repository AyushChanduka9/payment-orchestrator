-- When the outcome of an attempt became unknown: how long resolution takes is measured from here,
-- and a later failover can say it waited for a confirmation.
ALTER TABLE payment_attempts ADD COLUMN unknown_at timestamptz;
UPDATE payment_attempts SET unknown_at = updated_at WHERE state = 'unknown';

-- W3C trace context of the request that caused the row, so work done later by another process can
-- link back to it. Null when tracing is off.
ALTER TABLE payments ADD COLUMN traceparent text;
ALTER TABLE payment_attempts ADD COLUMN traceparent text;
ALTER TABLE outbox_events ADD COLUMN traceparent text;
