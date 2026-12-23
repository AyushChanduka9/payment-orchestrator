-- The failure-semantics invariants (docs/SPEC.md) that ledger.sql does not cover.
-- Every row returned is a violation; no rows means correct. One statement, so one consistent snapshot.
-- "Kept" charge: succeeded at the gateway and nobody has decided to give it back.
SELECT 'more than one kept charge' AS violation, p.id::text AS detail
  FROM payments p JOIN payment_attempts a ON a.payment_id = p.id AND a.state = 'succeeded'
 WHERE NOT EXISTS (SELECT 1 FROM reversals r WHERE r.attempt_id = a.id)
 GROUP BY p.id HAVING count(*) > 1
UNION ALL
SELECT 'kept charge on a payment that is not captured', a.id::text
  FROM payments p JOIN payment_attempts a ON a.payment_id = p.id AND a.state = 'succeeded'
 WHERE p.state NOT IN ('captured', 'refunded')
   AND NOT EXISTS (SELECT 1 FROM reversals r WHERE r.attempt_id = a.id)
UNION ALL
SELECT 'captured without a kept charge', p.id::text
  FROM payments p LEFT JOIN payment_attempts a ON a.id = p.captured_attempt_id AND a.payment_id = p.id
 WHERE p.state IN ('captured', 'refunded')
   AND (a.state IS DISTINCT FROM 'succeeded' OR EXISTS (SELECT 1 FROM reversals r WHERE r.attempt_id = a.id))
UNION ALL
SELECT 'refunded more than captured', p.id::text
  FROM payments p JOIN refunds r ON r.payment_id = p.id AND r.state <> 'failed'
 GROUP BY p.id, p.amount_minor, p.state
HAVING sum(r.amount_minor) > p.amount_minor OR p.state NOT IN ('captured', 'refunded')
UNION ALL
-- The next check can be up to 10 s (backoff) + 30 s (a dead worker's claim) after the deadline.
SELECT 'unresolved past its deadline', p.id::text FROM payments p
 WHERE p.state = 'resolving'
   AND (p.resolve_deadline IS NULL OR p.resolve_deadline < now() - interval '60 seconds')
UNION ALL
SELECT 'unknown attempt that nobody will check', a.id::text
  FROM payment_attempts a JOIN payments p ON p.id = a.payment_id
 WHERE a.state = 'unknown' AND (a.next_check_at IS NULL OR p.state NOT IN ('resolving', 'needs_review'))
UNION ALL
SELECT 'resolving without an unknown attempt', p.id::text FROM payments p
 WHERE p.state = 'resolving'
   AND NOT EXISTS (SELECT 1 FROM payment_attempts a WHERE a.payment_id = p.id AND a.state = 'unknown')
UNION ALL
-- The sweeper continues these after 15 s.
SELECT 'payment stopped moving', p.id::text FROM payments p
 WHERE p.state IN ('created', 'routing', 'attempt_pending') AND p.updated_at < now() - interval '2 minutes'
UNION ALL
-- The central rule, with the failover wait (D-079): nobody goes elsewhere before the "no" is believed.
SELECT 'moved on before the refusal was believed', r.attempt_id::text
  FROM gateway_refusals r JOIN payment_attempts a ON a.id = r.attempt_id
  JOIN payment_attempts n ON n.payment_id = a.payment_id AND n.attempt_no > a.attempt_no
 WHERE r.believed_at IS NULL OR n.created_at < r.believed_at;
