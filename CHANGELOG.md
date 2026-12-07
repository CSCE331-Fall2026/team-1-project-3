## Unreleased

### Checkout (#41, #58, #96, #97, #103)
- `POST /api/checkout` request is now `{locationId, checkoutKey?, staff?, lines[]}`, each
  line `{size: BOWL|PLATE|BIGGER_PLATE|null, quantity, itemIds[], totalCents?}`. The
  server prices every line from database prices (exact meal discount, HALF_UP), checks
  meal composition, and rejects a `totalCents` that differs. The old `items[]` shape is
  no longer accepted.
- Each meal's discount is split over its items in proportion to price, so no
  `receipt_item` line is negative and cents add up exactly (#41). Sides now carry part of
  the discount, so per-item revenue in reports shifts slightly; order totals do not.
- Statuses (body `{"outcome": ...}`): 200 SUCCESS (also a replay of the same
  `checkoutKey`); 400 invalid request, composition or price; 401 `staff:true` without a
  valid login; 403 `staff:true` with a login that is not Cashier or Manager; 409 confirmed
  failure, nothing recorded (out of stock, item unavailable, price changed); 422
  `checkoutKey` reused for a different order or login; 429 checkout-key memory full of
  in-flight orders, nothing recorded; 503 UNCERTAIN, the order may or may not exist.
- Duplicate-order protection is in server memory only (last 1000 keys): a restart, an
  evicted key or a second instance forgets it. No database migration.


## 2026-11-04: Database
- Reset the `receipt` and `receipt_item` ID sequences to the current max IDs
  (`setval`). The seed data was inserted with explicit IDs, so the sequences
  were at 2 and 10, and every checkout failed with a duplicate key. The
  generator now ends `Script.sql` and `Reset.sql` with a re-runnable sync of
  every identity/serial sequence, so reseeding needs no manual `setval`.
