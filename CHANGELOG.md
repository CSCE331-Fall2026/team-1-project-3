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

### Manager API and queries (#100, #101)
- Manager writes: 400 for invalid input (missing fields, non-positive IDs, unknown
  category or ingredient, stock below zero, number out of range, fractional numbers such
  as `1.5` or `2.0` for integer fields, app-wide via
  `spring.jackson.deserialization.accept-float-as-int=false`), 404 for a missing menu or
  inventory item, 409 for an ID already taken. Body `{"error": ...}`. No write answers
  200/201 with `false` any more.
- Manager read endpoints (`menu`, `stock`, `sales`, `stock-usage`, `receipts`) each run
  only their own query; the menu loads recipes in one query instead of one per item.
  Response shapes are unchanged.
- The kitchen Stock tab polls `GET /api/kitchen/stock` every 10 s, like the Orders tab.

### Database (documentation only, no schema change)
- `receipt.status` (`order_status` enum `PENDING`/`COMPLETED`, default `PENDING`) and
  its partial index `idx_receipt_pending` are part of `DesignSql.sql`. A database built
  before that needs `src/sql-scripts/sql/AddReceiptStatus.sql` (run once; existing
  receipts become `COMPLETED`). Never run `DesignSql.sql` on a populated database.
- Known limitation, not fixed (#104): stock-usage reports join past sales to the current
  `ingredient_list`, so editing a recipe changes what past sales appear to have used.
  No per-sale recipe snapshot exists and old sales cannot be reconstructed.

### Recommendation and order history APIs
- New `GET /api/manager/stock-recommendations?days=14` (Manager token, `days` 1 to 365):
  per ingredient `STOCK_MORE`, `MAINTAIN`, `STOCK_LESS` or `INSUFFICIENT_DATA`, with the
  usage numbers and reason behind it. Read-only. See `RECOMMENDATIONS-API.md`.
- New public `GET /api/top-sellers`: best seller per category over the last 30 days among
  items on today's menu; ties go to the lowest item ID; `[]` without sales.
- New `GET /api/cashier/orders?limit=20&locationId=` (Cashier or Manager token): recent
  receipts, newest first, with lines and cents totals. `limit` 1 to 100.


## 2026-11-04: Database
- Reset the `receipt` and `receipt_item` ID sequences to the current max IDs
  (`setval`). The seed data was inserted with explicit IDs, so the sequences
  were at 2 and 10, and every checkout failed with a duplicate key. The
  generator now ends `Script.sql` and `Reset.sql` with a re-runnable sync of
  every identity/serial sequence, so reseeding needs no manual `setval`.
