# Phase 11: the checkout, in plain words

Until now you needed three minutes and a chart to see what this project does. Now you choose a failure, press "Pay", and watch.

## Three people look at one payment

- **The customer** sees one line: "Paying", "Checking your payment. Please do not pay again.", "Paid".
- **The engine** sees only the answers it got. Sometimes it got none.
- **The gateways** know what really happened.

The page shows all three next to each other. The interesting moment is when they disagree: with "Charged, but the answer gets lost", the third table already says *charged* while the engine still says *no clear answer*.

## The six cards

| Card | What the engine does | Why |
| --- | --- | --- |
| Everything works | One gateway | |
| The gateway is broken | Gets an error, checks, tries another | An error 503 does not say whether money moved, so it checks before it moves on |
| The request gets lost | Waits 3 seconds, asks, hears "never seen it", tries another | Asks for at least 5 seconds before it believes "never seen it": the request could still be on its way |
| Charged, answer lost | Waits, asks, hears "yes, charged", stops | The same start as the card above, the opposite end. That is why guessing is not possible |
| Says no, then charges | Tries another at once. Seconds later the first charge appears and is sent back | A clear "no" is believed. When it was a lie, the engine repairs it |
| Not enough money | Stops | The customer has no more money at another gateway |

Lost and ghost are the heart of it. For the first seconds the engine **cannot** tell them apart.

## Why the card decides, and not a switch on the gateway

The first idea was a button "break Alpha". But the router learns. After a few failures it avoids Alpha, and the button does nothing any more. So the card says: whoever gets this payment **first** fails.

The engine does not know these cards. If it did, we would be showing a special path instead of the real one.

## A shop must not trust the browser

The browser sends which card and which method. Not the price: anybody can change what a browser sends. And not the shop's key: anybody can read what a browser has.

The browser does make up the order's key. If you double-click, or the connection breaks and you send again, it is the same key and therefore the same payment.

## Numbers that cannot drift

A landing page is where numbers go wrong: somebody measures again, and the page keeps the nicer old one. Here each number is stored with its sentence from `RESULTS.md`, and a test fails if that sentence is no longer there.

## What could go wrong

- Break twenty payments in a row, and you have really taught the router that those gateways are bad. It recovers as the results get old.
- For 30 seconds after a test payment you cannot start a scenario. Starting one wipes the simulator's memory, and the engine may still have a question.
- The page asks twice a second. Fine for a few visitors, not for a thousand.

## Questions to be able to answer

1. "Request lost" and "answer lost" look the same at first. What exactly tells them apart later?
2. Why would "try the next gateway after a timeout" work most of the time, and why is that worse than never working?
3. In the double charge case, why is the second gateway's charge kept and not the first one's?
4. Why does the browser choose the idempotency key and the server the price?
5. Why does the truth table come from the simulator and not from our database?
6. What would you have to change before a real shop could use this checkout?
