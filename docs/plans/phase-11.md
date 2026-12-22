# Phase 11 plan: checkout, live failure demo and landing page

Approved in advance by the owner ("plan phase 11 and approve and build it"). It adds nothing to the engine itself: the payment rules stay as they are, and this phase makes them visible to somebody who has two minutes.

**Exit:** from the browser, every test card ends as promised on the real stack, and the page shows from the gateways' own records that the customer paid at most once.

## 1. Test cards in the simulator
Some instruments always do the same thing, like the test cards of real providers. The fault hits **the first gateway that sees the payment**; every later one works normally.

| Instrument | First gateway | Must end as |
| --- | --- | --- |
| `test_ok` | charges | captured, one attempt |
| `test_declined` | the customer's bank says no | failed, one attempt, no failover |
| `test_down` | answers with an error, not charged | captured by a second gateway |
| `test_lost` | never answers, not charged | asked first, then captured by a second gateway |
| `test_ghost` | charges, but the answer and the webhook are lost | asked, captured by the first; no second charge |
| `test_double` | says no, then charges anyway 6 s later | captured by the second; the first is sent back |

Also: `GET /sim/charges?reference=` (what really happened to one payment), and no reset while a test payment is under way.

## 2. Checkout (`/checkout`)
The dashboard's server plays the shop: it knows the price and the merchant key, the browser only names a card. The browser makes the idempotency key, so a double click is one payment. Next to the shop, the page tells what the engine did, step by step, and what the gateways really did.

## 3. Landing page (`/`)
Inspired by the structure of hyperswitch.io (dark opening, one large picture, tiles with numbers, feature cards). Own text, own drawing, own colours; nothing is copied. Every number is one from `RESULTS.md`, and a test compares them. The missed goals are on the page too. The operator screens move from `/` to `/live`.

## 4. Tests first
Simulator: one test per card, plus isolation, UPI, reset lock. Dashboard: the words for every story, price and key stay on the server, numbers match `RESULTS.md`. End to end: `scripts/e2e-checkout.py` pays with every card on the real stack.

## Not in this phase
Real providers, card number fields, a public deployment, more shop features.
