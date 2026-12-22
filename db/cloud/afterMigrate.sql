-- Flyway runs this after every migration run in the cloud. It holds what differs per environment and
-- must not be in a public file: the values come from Secrets Manager as Flyway placeholders.
-- Local compose uses db/seed instead.

ALTER ROLE payorch_app LOGIN PASSWORD '${app_password}';

-- The demo merchant. Only the hash of its key is stored.
INSERT INTO merchants (id, name, api_key_hash, webhook_url, webhook_signing_secret)
VALUES ('00000000-0000-7000-8000-000000000001',
        'Demo Merchant',
        encode(sha256(convert_to('${merchant_key}', 'UTF8')), 'hex'),
        nullif('${merchant_webhook_url}', ''),
        '${merchant_signing}')
ON CONFLICT (id) DO UPDATE
    SET api_key_hash = EXCLUDED.api_key_hash,
        webhook_url = EXCLUDED.webhook_url,
        webhook_signing_secret = EXCLUDED.webhook_signing_secret;
