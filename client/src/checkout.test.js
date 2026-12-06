// Regression for #103 #58 #96 #97: checkout request shape, outcome mapping, keys, auth retry. Run with `npm test`.
import { test } from "node:test";
import assert from "node:assert/strict";

// auth.js reads sessionStorage; a fake one lets the tests hold a token that has not expired yet.
const store = new Map();
globalThis.sessionStorage = {
  getItem: (k) => store.get(k) ?? null,
  setItem: (k, v) => store.set(k, v),
  removeItem: (k) => store.delete(k),
};
const { api, mealLine, singleLine, lineTotal, checkoutLines, checkoutKey, checkoutResult } = await import("./lib.js");

const item = (itemId, categoryId, priceCents) => ({ itemId, categoryId, priceCents, name: `#${itemId}` });
const A = item(10, 1, 830), B = item(11, 1, 950), C = item(12, 1, 1100), RICE = item(20, 2, 440), DRINK = item(30, 3, 210);

test("meal prices match the server (CheckoutPricingTest / CheckoutApiTest)", () => {
  assert.equal(mealLine("BOWL", [A], RICE).unitCents, 774);
  assert.equal(mealLine("PLATE", [A, B], RICE).unitCents, 1003);
  assert.equal(mealLine("BIGGER_PLATE", [A, B, C], RICE).unitCents, 1275);
  assert.equal(mealLine("BOWL", [item(13, 1, 200)], item(21, 2, 465)).unitCents, 405); // #41 example
  assert.equal(mealLine("PLATE", [item(13, 1, 200), item(14, 1, 1380)], item(21, 2, 465)).unitCents, 924);
});

test("checkoutLines sends the meal structure and the shown total", () => {
  const plate = { ...mealLine("PLATE", [A, A], RICE), quantity: 2 };
  assert.deepEqual(checkoutLines([plate, singleLine(DRINK)]), [
    { size: "PLATE", quantity: 2, itemIds: [10, 10, 20], totalCents: lineTotal(plate) },
    { size: null, quantity: 1, itemIds: [30], totalCents: 210 },
  ]);
  assert.equal(lineTotal(plate), 1896);
});

test("checkout key is stable for an unchanged cart and new for a changed one", () => {
  const cart = [singleLine(DRINK)];
  assert.equal(checkoutKey(cart), checkoutKey(cart));
  assert.notEqual(checkoutKey(cart), checkoutKey([...cart]));
});

test("outcome mapping keeps UNCERTAIN locked and separates FAILURE / SESSION", () => {
  const err = (status, body) => Object.assign(new Error("x"), { status, body });
  assert.equal(checkoutResult("SUCCESS"), "SUCCESS");
  assert.equal(checkoutResult("UNCERTAIN"), "UNCERTAIN");
  assert.equal(checkoutResult(null, new TypeError("network")), "UNCERTAIN");
  assert.equal(checkoutResult(null, err(503, { outcome: "UNCERTAIN" })), "UNCERTAIN");
  assert.equal(checkoutResult(null, err(504, null)), "UNCERTAIN"); // proxy timeout: may have been recorded
  assert.equal(checkoutResult(null, err(409, { outcome: "FAILURE" })), "FAILURE");
  assert.equal(checkoutResult(null, err(400, { outcome: "FAILURE" })), "FAILURE");
  assert.equal(checkoutResult(null, err(401, { outcome: "FAILURE" })), "SESSION");
  assert.equal(checkoutResult(null, err(422, { outcome: "FAILURE" })), "FAILURE");
  assert.equal(checkoutResult(null, err(429, { outcome: "FAILURE" })), "FAILURE");
});

test("ambiguous checkout responses stay UNCERTAIN; login refusals are never recorded", () => {
  const err = (status, body) => Object.assign(new Error("x"), { status, body });
  // 2xx without a recognised SUCCESS
  assert.equal(checkoutResult(undefined), "UNCERTAIN");
  assert.equal(checkoutResult("FAILURE"), "UNCERTAIN");
  assert.equal(checkoutResult("SOMETHING_NEW"), "UNCERTAIN");
  // 4xx that the checkout did not confirm (proxy pages, bodies without an outcome)
  assert.equal(checkoutResult(null, err(400, null)), "UNCERTAIN");
  assert.equal(checkoutResult(null, err(404, { error: "Not Found" })), "UNCERTAIN");
  assert.equal(checkoutResult(null, err(409, { outcome: "SOMETHING_NEW" })), "UNCERTAIN");
  assert.equal(checkoutResult(null, err(409, { outcome: "UNCERTAIN" })), "UNCERTAIN");
  // 5xx is never a confirmed failure, even with a FAILURE body
  assert.equal(checkoutResult(null, err(500, { outcome: "FAILURE" })), "UNCERTAIN");
  assert.equal(checkoutResult(null, err(502, null)), "UNCERTAIN");
  // Spring Security's 401/403 have no body but are refused before the controller runs
  assert.equal(checkoutResult(null, err(401, null)), "SESSION");
  assert.equal(checkoutResult(null, err(403, null)), "FAILURE");
  assert.equal(checkoutResult(null, err(403, { outcome: "FAILURE" })), "FAILURE");
});

test("api() attaches the body and never retries an auth-required request anonymously", async () => {
  const exp = Math.floor(Date.now() / 1000) + 3600;
  const token = `x.${Buffer.from(JSON.stringify({ exp })).toString("base64url")}.y`;
  const calls = [];
  globalThis.fetch = async (url, init) => {
    calls.push(init.headers.Authorization ?? null);
    return new Response(JSON.stringify({ outcome: "FAILURE" }), { status: 401 });
  };
  store.set("pos.accessToken", token);
  await assert.rejects(api("/checkout", { method: "POST", body: {}, auth: true }),
    (e) => e.status === 401 && e.body.outcome === "FAILURE");
  assert.deepEqual(calls, [`Bearer ${token}`]); // one request, with the token
  assert.equal(store.has("pos.accessToken"), false); // rejected token dropped

  calls.length = 0;
  globalThis.fetch = async () => new Response(JSON.stringify({ outcome: "UNCERTAIN" }), { status: 503 });
  await assert.rejects(api("/checkout", { method: "POST", body: {} }),
    (e) => e.status === 503 && e.body.outcome === "UNCERTAIN");
});
