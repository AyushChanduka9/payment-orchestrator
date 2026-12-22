-- LOCAL DEVELOPMENT AND TESTS ONLY. Never part of the cloud migration path.
-- One merchant with a published test API key:  test_key_dev_merchant_1
-- (api_key_hash below is its SHA-256; the webhook secret is a dev placeholder).
INSERT INTO merchants (id, name, api_key_hash, webhook_url, webhook_signing_secret)
VALUES ('00000000-0000-7000-8000-000000000001',
        'Dev Merchant',
        'e2ed867c7f938f993b624f5af1a9719a2043c3452b67ec1f1cdad0fd4928ad71',
        NULL,
        'whsec_merchant_dev')
ON CONFLICT (id) DO UPDATE
    SET name = EXCLUDED.name,
        api_key_hash = EXCLUDED.api_key_hash,
        webhook_signing_secret = EXCLUDED.webhook_signing_secret;

-- The services' own database user (see V10). In the cloud its password comes from Secrets Manager.
ALTER ROLE payorch_app LOGIN PASSWORD 'payorch_app';
