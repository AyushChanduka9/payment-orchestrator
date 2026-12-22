-- Checks the books against the payments. Every row returned is a violation; no rows means correct.
WITH balances AS (
    SELECT e.account, sum(CASE e.side WHEN 'debit' THEN e.amount_minor ELSE -e.amount_minor END) AS bal
      FROM ledger_entries e GROUP BY e.account
), charges AS (
    SELECT a.id, a.gateway, a.fee_minor, p.amount_minor
      FROM payment_attempts a JOIN payments p ON p.id = a.payment_id
     WHERE a.state IN ('succeeded', 'reversed')
)
SELECT 'total debits differ from total credits' AS violation, sum(bal)::text AS detail
  FROM balances HAVING sum(bal) <> 0
UNION ALL
SELECT 'journal does not balance', journal_id::text FROM ledger_entries GROUP BY journal_id
 HAVING sum(CASE side WHEN 'debit' THEN amount_minor ELSE -amount_minor END) <> 0
UNION ALL
SELECT 'charge without a ledger entry', c.id::text FROM charges c
 WHERE NOT EXISTS (SELECT 1 FROM ledger_journals j
                    WHERE j.ref_id = c.id AND j.event IN ('capture', 'late_charge'))
UNION ALL
SELECT 'ledger entry without a charge', j.ref_id::text FROM ledger_journals j
 WHERE j.event IN ('capture', 'late_charge') AND NOT EXISTS (SELECT 1 FROM charges c WHERE c.id = j.ref_id)
UNION ALL
SELECT 'charge without a known fee', id::text FROM charges WHERE fee_minor IS NULL
UNION ALL
-- What each gateway should owe us, computed from the payments alone.
SELECT 'gateway_clearing is wrong', g.gateway || ': ledger ' || coalesce(b.bal, 0) || ', payments ' || g.want
  FROM (SELECT gw.gateway,
               coalesce((SELECT sum(amount_minor - coalesce(fee_minor, 0)) FROM charges c WHERE c.gateway = gw.gateway), 0)
             - coalesce((SELECT sum(amount_minor) FROM refunds r WHERE r.gateway = gw.gateway AND r.state = 'succeeded'), 0)
             - coalesce((SELECT sum(amount_minor) FROM reversals r WHERE r.gateway = gw.gateway AND r.state = 'done'), 0) AS want
          FROM (SELECT DISTINCT gateway FROM payment_attempts) gw) g
  LEFT JOIN balances b ON b.account = 'gateway_clearing:' || g.gateway
 WHERE coalesce(b.bal, 0) <> g.want
UNION ALL
SELECT 'refunds_payable is wrong', x.have || ' vs ' || x.want
  FROM (SELECT coalesce((SELECT -sum(bal) FROM balances WHERE account LIKE 'refunds_payable:%'), 0) AS have,
               coalesce((SELECT sum(amount_minor) FROM refunds WHERE state IN ('pending', 'needs_review')), 0) AS want) x
 WHERE x.have <> x.want
UNION ALL
SELECT 'customer_refunds_payable is wrong', x.have || ' vs ' || x.want
  FROM (SELECT coalesce((SELECT -bal FROM balances WHERE account = 'customer_refunds_payable'), 0) AS have,
               coalesce((SELECT sum(amount_minor) FROM reversals WHERE state <> 'done'), 0) AS want) x
 WHERE x.have <> x.want
UNION ALL
SELECT 'reserved refunds are wrong', p.id::text FROM payments p
 WHERE p.refund_reserved_minor <> coalesce((SELECT sum(amount_minor) FROM refunds r
                                             WHERE r.payment_id = p.id AND r.state <> 'failed'), 0)
UNION ALL
SELECT 'refunded state is wrong', p.id::text FROM payments p
 WHERE (p.state = 'refunded') <> (p.amount_minor = coalesce(
           (SELECT sum(amount_minor) FROM refunds r WHERE r.payment_id = p.id AND r.state = 'succeeded'), 0));
