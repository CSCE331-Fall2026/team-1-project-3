import { accessToken, forgetToken, startLogin } from "./auth.js";

// Shared helpers: API client, money (integer cents instead of BigDecimal),
// MealSize, and the CartLine / checkout request logic.

export const CATEGORY = { MAIN: 1, SIDE: 2, DRINK: 3 };
export const MAX_PRICE_CENTS = 9_999_999_999;
export const MAX_STOCK = 99_999_999;

export const money = (cents) => `$${(cents / 100).toFixed(2)}`;

// "5", "5.5", "5.50" -> cents; null if invalid or out of range.
export function parsePrice(text) {
  const t = text.trim();
  if (!/^\d+(\.\d{1,2})?$/.test(t)) return null;
  const cents = Math.round(parseFloat(t) * 100);
  return cents <= MAX_PRICE_CENTS ? cents : null;
}

function send(path, method, body, signal) {
  const headers = {};
  if (body) {
    headers["Content-Type"] = "application/json";
  }
  // send the login token if there is one, the server uses it to check the role
  const token = accessToken();
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }
  return fetch(`/api${path}`, {
    method,
    headers,
    body: body ? JSON.stringify(body) : undefined,
    signal,
  });
}

// `auth: true` marks a request that must not run without the login (cashier checkout): on a 401 it is
// not retried anonymously and does not redirect, the caller handles err.status === 401.
export async function api(path, { method = "GET", body, signal, auth = false } = {}) {
  let res = await send(path, method, body, signal);
  // AI generated, fixes from Pablo's review on PR #69 (old tokens breaking the menu after a restart)
  // the server rejected our token (like after a restart), drop it and try again without it
  // public stuff like the menu still works, and manager stuff sends you to log in again
  if (res.status === 401 && accessToken()) {
    forgetToken();
    if (!auth) {
      res = await send(path, method, body, signal);
      if (res.status === 401) {
        startLogin();
      }
    }
  }
  const data = await res.json().catch(() => null);
  if (!res.ok) {
    const err = new Error(data?.error ?? res.statusText);
    err.status = res.status;
    err.body = data; // checkout reads {outcome} from it (#58)
    throw err;
  }
  return data;
}

// MealSize enum. `discount` is the original BigDecimal multiplier scaled by 1e5 (0.39068 -> 39068)
// so the price math stays in integers.
export const MEAL_SIZES = {
  BOWL: { label: "Bowl", mains: 1, discount: 39068 },
  PLATE: { label: "Plate", mains: 2, discount: 54839 },
  BIGGER_PLATE: { label: "Bigger Plate", mains: 3, discount: 61598 },
};

// CartLine. `key` is null for meals, so (as in the Java) only single items merge.
let nextLineId = 1;
const makeLine = (key, label, unitCents, components, size = null) => ({
  id: nextLineId++, // stable React key
  key,
  label,
  unitCents,
  components,
  size, // MEAL_SIZES key, null for a single item
  quantity: 1,
});

export const singleLine = (r) => makeLine(`item:${r.itemId}`, r.name, r.priceCents, [r]);

export function mealLine(size, mains, side) {
  const components = [...mains, side];
  const list = components.reduce((sum, c) => sum + c.priceCents, 0);
  const { label, discount } = MEAL_SIZES[size];
  const unit = Math.floor((list * (100000 - discount) + 50000) / 100000); // HALF_UP at 2 decimals
  return makeLine(null, label, unit, components, size);
}

export const lineTotal = (l) => l.unitCents * l.quantity;

export const describeLine = (l) =>
  `${l.quantity}x ${l.label}` +
  (l.components.length > 1 ? ` (${l.components.map((c) => c.name).join(", ")})` : "") +
  ` ${money(lineTotal(l))}`;

// #103: the checkout request carries the meal structure; the server prices every line
// from the database and refuses the order if a totalCents differs from what the customer was shown.
export const checkoutLines = (lines) =>
  lines.map((l) => ({
    size: l.size,
    quantity: l.quantity,
    itemIds: l.components.map((c) => c.itemId),
    totalCents: lineTotal(l),
  }));

// #97: one idempotency key per cart; a retry of the unchanged cart reuses it, any
// cart change (a new array) gets a new one, so the server records the order at most once.
const checkoutKeys = new WeakMap();
export function checkoutKey(cart) {
  if (!checkoutKeys.has(cart)) checkoutKeys.set(cart, crypto.randomUUID());
  return checkoutKeys.get(cart);
}

// What a checkout response means for the UI (#58): SUCCESS, FAILURE (not recorded, may retry),
// SESSION (staff login expired, not recorded) or UNCERTAIN (maybe recorded, do not retry).
// Anything the server did not clearly confirm counts as UNCERTAIN, which keeps the screen locked.
export function checkoutResult(outcome, err) {
  if (!err) return outcome === "SUCCESS" ? "SUCCESS" : "UNCERTAIN"; // a 2xx is only trusted with SUCCESS
  // 401/403 are refused before anything is written (security filter, or the checkout's own login check)
  if (err.status === 401) return "SESSION";
  if (err.status === 403) return "FAILURE";
  // other 4xx only count as failed when the checkout itself said FAILURE (a proxy error page does not)
  if (err.status >= 400 && err.status < 500 && err.body?.outcome === "FAILURE") return "FAILURE";
  return "UNCERTAIN"; // no response, a 5xx, or an unrecognised body
}
