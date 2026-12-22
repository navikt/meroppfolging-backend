INSERT INTO outbox (uuid, message_type, dedup_key, external_ref, payload, available_at)
SELECT gen_random_uuid(),
       'PUBLISER_KARTLEGGINGSSVAR',
       k.uuid::text,
       k.uuid::text,
       '{}'::jsonb,
       k.created_at
FROM KARTLEGGINGSPORSMAL k
ON CONFLICT (message_type, dedup_key) DO NOTHING;
