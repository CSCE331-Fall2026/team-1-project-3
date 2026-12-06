import { accessToken, forgetToken, startLogin } from "./auth.js";

// Shared helpers: API client, money (integer cents instead of BigDecimal),
// MealSize, and the CartLine / flattenCart logic.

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

export async function api(path, { method = "GET", body, signal } = {}) {
  let res = await send(path, method, body, signal);
  // AI generated, fixes from Pablo's review on PR #69 (old tokens breaking the menu after a restart)
  // the server rejected our token (like after a restart), drop it and try again without it
  // public stuff like the menu still works, and manager stuff sends you to log in again
  if (res.status === 401 && accessToken()) {
    forgetToken();
    res = await send(path, method, body, signal);
    if (res.status === 401) {
      startLogin();
    }
  }
  const data = await res.json().catch(() => null);
  if (!res.ok) {
    const err = new Error(data?.error ?? res.statusText);
    err.status = res.status;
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
const makeLine = (key, label, unitCents, components) => ({
  id: nextLineId++, // stable React key
  key,
  label,
  unitCents,
  components,
  quantity: 1,
});

export const singleLine = (r) => makeLine(`item:${r.itemId}`, r.name, r.priceCents, [r]);

export function mealLine(size, mains, side) {
  const components = [...mains, side];
  const list = components.reduce((sum, c) => sum + c.priceCents, 0);
  const { label, discount } = MEAL_SIZES[size];
  const unit = Math.max(side.priceCents, Math.floor((list * (100000 - discount) + 50000) / 100000));
  return makeLine(null, label, unit, components);
}

export const lineTotal = (l) => l.unitCents * l.quantity;
const lineDiscount = (l) => l.components.reduce((s, c) => s + c.priceCents, 0) - l.unitCents;

export const describeLine = (l) =>
  `${l.quantity}x ${l.label}` +
  (l.components.length > 1 ? ` (${l.components.map((c) => c.name).join(", ")})` : "") +
  ` ${money(lineTotal(l))}`;

// Port of flattenCart(): per-item quantity / list price / total, with the meal discount
// spread accross the proteins by price so that a cheap main cannot go below 0$
export function flattenCart(lines) {
  const items = new Map();
  for (const line of lines) {
    const proteins = line.components.length - 1;
    const cents = lineDiscount(line);
    let mainsTotal = 0;
    for (let i = 0; i < proteins; i++) {
      mainsTotal += line.components[i].priceCents;
    }
    let pricesSoFar = 0;
    let takenSoFar = 0;
    line.components.forEach((c, i) => {
      let unit = c.priceCents;
      if (i < proteins && mainsTotal > 0) {
        pricesSoFar += c.priceCents;
        let taken = Math.floor((cents * pricesSoFar) / mainsTotal);
        unit = unit - (taken - takenSoFar);
        takenSoFar = taken;
      }
      const e = items.get(c.itemId) ?? {
        itemId: c.itemId,
        quantity: 0,
        listPriceCents: c.priceCents,
        totalCents: 0,
      };
      e.quantity += line.quantity;
      e.totalCents += unit * line.quantity;
      items.set(c.itemId, e);
    });
  }
  return [...items.values()];
}
