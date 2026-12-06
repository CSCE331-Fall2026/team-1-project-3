import { useCallback, useEffect, useState, useRef } from "react";
import {
  Bar, BarChart, CartesianGrid, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis,
} from "recharts";
import { DateRangePicker } from "./components/DateRangePicker/DateRangePicker";
import { api, money, parsePrice, MAX_STOCK } from "./lib.js";
import { FormDialog, Notice } from "./ui.jsx";
import pandaImg from "./resources/PandaExpress.png";
import LoginIcon from "./resources/login_icon.svg?react";

const TOOLBAR = "flex gap-3 items-center px-3.5 py-2";
const TOOLBAR_TITLE = "text-[20px] font-bold";
const ROW = "flex gap-2.5 items-center px-2.5 py-[5px] border-b border-[#ddd]";
const INFO = "flex-1 whitespace-pre-line font-bold text-black";

const LOAD_FAILED = ["Manager Load Failed", "The manager data could not be loaded.", "Please check the database connection and try again."];
const POLL_MS = 10_000;
const TIMEOUT_MS = 15_000;

export function createLoader(load, onResult, timeoutMs = TIMEOUT_MS) {
  let controller = null;
  let queued = false;
  let stopped = false;
  const reload = () => {
    if (stopped) return;
    if (controller) { queued = true; return; }
    const current = (controller = new AbortController());
    const timer = setTimeout(() => current.abort(new DOMException("The request timed out.", "TimeoutError")), timeoutMs);
    load(current.signal)
      .then(
        // api() turns an abort mid-body into a null success, so an aborted request never counts as data.
        (data) => !stopped && (current.signal.aborted ? onResult(current.signal.reason) : onResult(null, data)),
        (err) => {
          if (!stopped && err.name !== "AbortError") onResult(err);
        })
      .finally(() => {
        clearTimeout(timer);
        controller = null;
        if (queued) { queued = false; reload(); }
      });
  };
  return { reload, stop() { stopped = true; controller?.abort(); } };
}

// Fetch-on-mount hook (replaces runQuery + the controllerActive guard).
function useApi(path, notify) {
  const [state, setState] = useState({ data: null, error: null, loading: true,});
  const loader = useRef(null);

  const reload = useCallback(() => {
    setState((s) => ({ ...s, loading: true, error: null }));
    loader.current?.reload();
  }, []);

  const setData = useCallback((updater) => {
    setState((s) => ({
      ...s,
      data: typeof updater === "function"
        ? updater(s.data)
        : updater,
    }));
  }, []);

  useEffect(() => {
    const l = createLoader(
      (signal) => api(path, { signal }),
      (error, data) => {
        if (error) {
          setState((s) => ({
            ...s,
            error,
            loading: false,
          }));

          if (error.name !== "AbortError") {
            notify?.(...LOAD_FAILED);
          }
        } else {
          setState({ data, error: null, loading: false, });
        }
      }
    );

    loader.current = l;
    l.reload();

    return () => {
      l.stop();
      loader.current = null;
    };
  }, [path, notify]);

  return { ...state, reload, setData };
}

function LoadBar({ loading, error, hasData, reload }) {
  if (loading && !hasData) {
    return <p>Loading...</p>;
  }

  return (
    <div className="flex gap-3 items-center mb-3">
      <button onClick={reload} disabled={loading}>{loading ? "Refreshing..." : error ? "Retry" : "Refresh"}</button>
      {error && (
        <span role="alert" className="text-[#b00020] font-bold">
          {hasData ? "Could not refresh; showing the last loaded data. " : "Could not load data. "}
        </span>
      )}
    </div>
  );
}

const dbError = (notify, op, details) => notify("Database Error", `Unable to ${op}`, details);

/* ------------------------------ Menu Items ------------------------------ */
function MenuTab({ notify, ask }) {
  const { data: items, loading, error, reload, setData } = useApi("/manager/menu", notify);
  const [busyId, setBusyId] = useState(null);

  async function editItem(item) { 
    //current item details (prefill)
    const currentItemId = item.itemId;
    const currentCategoryId = item.categoryId;
    const currentPrice = item.priceCents ? (item.priceCents / 100).toFixed(2) : "";
    const currentUnitSize = item.unitSize || "";
    const currentName = item.name || "";
    const currentNutrition = item.nutrition || "";

    //ingredient retrieval
    let ingredients = [];
    try {
      const res = await api("/manager/inventory", { method: "GET" });
      ingredients = res?.inventory || [];
    } catch {
      notify("Error", "Failed to load ingredients", "Could not get ingredient list.");
      return;
    }

    //current ingredient IDs for this menu item
    let currentIngredientIds = [];
    try {
      const res = await api(`/manager/menu/${currentItemId}/ingredients`, { method: "GET" });
      currentIngredientIds = res?.ingredientIds || [];
      console.log("Current ingredient IDs for item", currentItemId, ":", currentIngredientIds);
    } catch (error) {
      console.error("Error fetching current ingredient IDs:", currentItemId, error);
      alert("Unable to load this item's ingredients. Please try again.");
      return;
    }

    //Prefilling
    const v = await ask({
      title: "Edit Menu Item",
      header: "Edit details for: " + currentName,
      submitLabel: "Next: Select Ingredients",
      fields: [
        { name: "itemId", label: "Item ID:", defaultValue: currentItemId },
        { name: "categoryId", label: <span>Category ID<br />(1 - entree,<br />2 - appetizer,<br />3 - drink):</span>, defaultValue: currentCategoryId },
        { name: "nutrition", label: <span>Nutrition Info<br />(eg. calories<br />and allergens):</span>, defaultValue: currentNutrition, multiline: true },
        { name: "price", label: "Item Price:", defaultValue: currentPrice },
        { name: "unitSize", label: <span>Unit Size<br />(eg. grams per serving):</span>, defaultValue: currentUnitSize },
        { name: "name", label: "Item Name:", defaultValue: currentName },
      ],
    });

    if (!v) return;

    //validate input
    const priceCents = parsePrice(v.price);
    if (
      !/^\d+$/.test(v.itemId.trim()) ||
      !/^\d+$/.test(v.categoryId.trim()) ||
      priceCents === null
    ) {
      return notify("Input Error", "Invalid Input",
        "Please provide valid item and category numbers and a price from 0.00 to 99999999.99 (max two decimals).");
    }

    //show ingredient selection prechecked
    const selectedIngredientIds = await showIngredientDialog(ingredients, currentIngredientIds);
    if (selectedIngredientIds === null) return;

    //update
    setBusyId("edit");
    try {
      const { updated } = await api(`/manager/menu/${currentItemId}`, {
        method: "PUT",
        body: {
          itemId: Number(v.itemId),
          categoryId: Number(v.categoryId),
          nutrition: v.nutrition,
          priceCents,
          unitSize: v.unitSize,
          name: v.name,
          ingredientIds: selectedIngredientIds,
        },
      });
      if (updated) reload();
      } catch (e) {
        console.error("Error updating menu item:", e);
        dbError(notify, "edit menu item", e.status < 500 ? e.message : "The menu item was not updated.");
      } finally {
        setBusyId(null);
    }
  }

  async function removeItem(item) {
    setBusyId(item.itemId);
    try {
      const { removed } = await api(`/manager/menu/${item.itemId}`, { method: "DELETE" });
      if (removed) setData((list) => list.filter((i) => i.itemId !== item.itemId));
      else dbError(notify, "remove menu item", "The menu item was not active.");
    } catch (e) {
      dbError(notify, "remove menu item", e.status < 500 ? e.message : "The database update failed.");
    } finally {
      setBusyId(null);
    }
  }

  async function addItem() {
    //get ingredients
    let ingredients = [];
    try {
      const res = await api("/manager/inventory", { method: "GET" });
      ingredients = res?.inventory || [];
    } catch {
      notify("Error", "Failed to load ingredients", "Could not get ingredient list.");
      return;
    }

    //Main item details
    const v = await ask({
      title: "Add Menu Item",
      header: "Enter the details for the new menu item:",
      submitLabel: "Next: Select Ingredients",
      fields: [
        { name: "itemId", label: "Item ID:" },
        { name: "categoryId", label: <span>Category ID<br />(1 - entree,<br />2 - appetizer,<br />3 - drink):</span> },
        { name: "nutrition", label: <span>Nutrition Info<br />(eg. calories<br />and allergens):</span>, 
          defaultValue: "Calories: \nTotal Fat: \nSaturated Fat: \nTrans Fat: \nCholesterol: \nSodium: \nTotal Carbohydrate: \nDietary Fiber: \nTotal Sugars: \nProtein: ", 
          multiline: true },
        { name: "price", label: "Item Price:" },
        { name: "unitSize", label: <span>Unit Size<br />(eg. grams per serving):</span> },
        { name: "name", label: "Item Name:" },
      ],
    });

    if (!v) return;

    //validate input
    const priceCents = parsePrice(v.price);
    if (
      !/^\d+$/.test(v.itemId.trim()) ||
      !/^\d+$/.test(v.categoryId.trim()) ||
      priceCents === null
    ) {
      return notify("Input Error", "Invalid Input",
        "Please provide valid item and category numbers and a price from 0.00 to 99999999.99 (max two decimals).");
    }

    //show ingredient selection
    const selectedIngredientIds = await showIngredientDialog(ingredients);
    if (selectedIngredientIds === null) return;

    //submit new menu item
    setBusyId("add");
    try {
      const { added } = await api("/manager/menu", {
        method: "POST",
        body: {
          itemId: Number(v.itemId),
          categoryId: Number(v.categoryId),
          nutrition: v.nutrition,
          priceCents,
          unitSize: v.unitSize,
          name: v.name,
          ingredientIds: selectedIngredientIds,
        },
      });
      if (added) reload();
    } catch (e) {
      console.error("Error adding menu item:", e);
      dbError(notify, "add menu item", e.status < 500 ? e.message : "The menu item was not added.");
    } finally {
      setBusyId(null);
    }
  }

  async function showIngredientDialog(ingredients, preCheckedIds = []) {
    return new Promise((resolve) => {
      const selected = new Set(preCheckedIds);

      const modal = document.createElement('div');
      modal.style.cssText = `
        position: fixed;
        top: 0;
        left: 0;
        width: 100%;
        height: 100%;
        background: rgba(0,0,0,0.6);
        display: flex;
        align-items: center;
        justify-content: center;
        z-index: 1000;
      `;

      const content = document.createElement('div');
      content.style.cssText = `
        background: white;
        padding: 24px;
        border-radius: 8px;
        max-width: 500px;
        max-height: 80vh;
        overflow-y: auto;
      `;

      const title = document.createElement('h3');
      title.textContent = 'Select Ingredients:';
      title.style.marginTop = '0';
      content.appendChild(title);

      const list = document.createElement('div');
      list.style.margin = '16px 0';

      ingredients.forEach((ing) => {
        const label = document.createElement('label');
        label.style.cssText = `
          display: block;
          padding: 8px 0;
          cursor: pointer;
          border-bottom: 1px solid #eee;
        `;

        const checkbox = document.createElement('input');
        checkbox.type = 'checkbox';
        checkbox.dataset.invId = ing.inventoryId;
        checkbox.style.marginRight = '8px';

        const invId = Number(ing.inventoryId);
        if (preCheckedIds.includes(invId)) {
          checkbox.checked = true;
        }

        checkbox.addEventListener('change', () => {
          if (checkbox.checked) {
            selected.add(invId);
          } else {
            selected.delete(invId);
          }
        });

        const text = document.createTextNode(ing.name);
        label.appendChild(checkbox);
        label.appendChild(text);
        list.appendChild(label);
      });

      content.appendChild(list);

      const buttons = document.createElement('div');
      buttons.style.cssText = `
        margin-top: 16px;
        display: flex;
        justify-content: flex-end;
        gap: 12px;
      `;

      const cancelBtn = document.createElement('button');
      cancelBtn.textContent = 'Cancel';
      cancelBtn.addEventListener('click', () => {
        modal.remove();
        resolve(null);
      });

      const confirmBtn = document.createElement('button');
      confirmBtn.textContent = 'Confirm';
      confirmBtn.addEventListener('click', () => {
        modal.remove();
        console.log("Selected ingredients:", Array.from(selected));
        resolve(Array.from(selected));
      });

      buttons.appendChild(cancelBtn);
      buttons.appendChild(confirmBtn);
      content.appendChild(buttons);

      modal.appendChild(content);
      document.body.appendChild(modal);

      modal.addEventListener('click', (e) => {
        if (e.target === modal) {
          modal.remove();
          resolve(null);
        }
      });
    });
  }

  return (
    
    <>
    <div>
      <div style={{ display: "flex", justifyContent: "center" }}>
        <h1 style={{ fontSize: "24px", fontWeight: "bold" }}>Menu Items</h1>
      </div>

      <LoadBar loading={loading} error={error} hasData={items !== null} reload={reload}/>
      <button disabled={busyId === "add"} onClick={addItem} style={{ marginBottom: "20px" }}>Add Menu Item</button>

      <div>
        <h2 style={{ fontSize: "20px", fontWeight: "bold" }}>Entrees</h2>
        <ul>
          {items?.map((i) => (i.categoryId === 1 ? (
            <li key={i.itemId} className={ROW} style={{ backgroundColor: i.itemId % 2 !== 0 ? "#dbdbdb" : "transparent"}}>
              <span className={INFO}>
                {`#${i.itemId} ${i.name}:\n`}
                {"- Price: "}{money(i.priceCents)}{"\n"}
                {"- Nutrition Info:\n"}
                {i.nutrition.split("\n").map((line, index) => (
                  <span key={index} style={{ marginLeft: "16px" }}>
                    {"- "}{line}{"\n"}
                  </span>
                ))}
              </span>
              <button disabled={busyId === i.itemId} onClick={() => editItem(i)}>Edit Item</button>
              <button disabled={busyId === i.itemId} onClick={() => removeItem(i)}>Remove Item</button>
            </li>
          ) : null))}
        </ul>
      </div>

      <hr style={{ margin: "20px 0 20px 0" }}></hr>

      <div>
        <h2 style={{ fontSize: "20px", fontWeight: "bold" }}>Sides</h2>
        <ul>
          {items?.map((i) => (i.categoryId === 2 ? (
            <li key={i.itemId} className={ROW} style={{ backgroundColor: i.itemId % 2 !== 0 ? "#dbdbdb" : "transparent"}}>
              <span className={INFO}>
                {`#${i.itemId} ${i.name}:\n`}
                {"- Price: "}{money(i.priceCents)}{"\n"}
                {"- Nutrition Info:\n"}
                {i.nutrition.split("\n").map((line, index) => (
                  <span key={index} style={{ marginLeft: "16px" }}>
                    {"- "}{line}{"\n"}
                  </span>
                ))}
              </span>
              <button disabled={busyId === i.itemId} onClick={() => editItem(i)}>Edit Item</button>
              <button disabled={busyId === i.itemId} onClick={() => removeItem(i)}>Remove Item</button>
            </li>
          ) : null))}
        </ul>
      </div>

      <hr style={{ margin: "20px 0 20px 0" }}></hr>

      <div>
        <h2 style={{ fontSize: "20px", fontWeight: "bold" }}>Drinks</h2>
        <ul>
          {items?.map((i) => (i.categoryId === 3 ? (
            <li key={i.itemId} className={ROW} style={{ backgroundColor: i.itemId % 2 !== 0 ? "#dbdbdb" : "transparent"}}>
              <span className={INFO}>
                {`#${i.itemId} ${i.name}:\n`}
                {"- Price: "}{money(i.priceCents)}{"\n"}
                {"- Nutrition Info:\n"}
                {i.nutrition.split("\n").map((line, index) => (
                  <span key={index} style={{ marginLeft: "16px" }}>
                    {"- "}{line}{"\n"}
                  </span>
                ))}
              </span>
              <button disabled={busyId === i.itemId} onClick={() => editItem(i)}>Edit Item</button>
              <button disabled={busyId === i.itemId} onClick={() => removeItem(i)}>Remove Item</button>
            </li>
          ) : null))}
        </ul>
      </div>

    </div>
    </>
  );
}

/* ------------------------------ Ingredient Stock ------------------------------ */
const sortStock = (list) => [...list].sort((a, b) => a.stock - b.stock || a.inventoryId - b.inventoryId);
// red below minimum, yellow up to 1.5x minimum, otherwise white
const stockColor = ({ stock, minStock }) =>
  stock < minStock ? "#FF3333" : stock <= Math.floor(minStock * 1.5) ? "#FFCC00" : "#FFFFFF";

function StockTab({ notify, ask }) {
  const { data: items, loading, error, reload, setData } = useApi("/manager/stock", notify);
  const [busyId, setBusyId] = useState(null);

  async function changeStock(item) {
    const v = await ask({
      title: "Add/Subtract Stock", header: "Enter the change in stock (add a '-' if decreasing stock):",
      fields: [{ name: "delta", label: "Change in stock:" }],
    });
    if (!v) return;
    const text = v.delta.trim();
    if (!/^[+-]?\d+$/.test(text) || Math.abs(Number(text)) > MAX_STOCK)
      return dbError(notify, "update stock", "Enter a whole number no larger than 99999999 (negative to decrease).");
    const delta = Number(text);
    if (delta === 0) return;
    setBusyId(item.inventoryId);
    try {
      const r = await api(`/manager/stock/${item.inventoryId}`, { method: "PATCH", body: { delta } });
      if (r.stock !== null) {
        setData((list) => sortStock(list.map((i) => (i.inventoryId === item.inventoryId ? { ...i, stock: r.stock } : i))));
        if (!r.updated) dbError(notify, "update stock", `The stock value changed. Current stock: ${r.stock}`);
      } else if (r.missing) {
        setData((list) => list.filter((i) => i.inventoryId !== item.inventoryId));
        dbError(notify, "update stock", "The inventory record no longer exists.");
      }
    } catch (e) {
      dbError(notify, "update stock", e.status < 500 ? e.message : "The database update failed.");
    } finally {
      setBusyId(null);
    }
  }

  async function addIngredient() {
    //Main item details
    const v = await ask({
      title: "Add Ingredient",
      header: "Enter the details for the new ingredient:",
      submitLabel: "Add Ingredient",
      fields: [
        { name: "inventoryId", label: "Inventory ID:" },
        { name: "name", label: "Ingredient Name:" },
        { name: "stock", label: "Initial Stock:" },
        { name: "minStock", label: "Minimum Stock:" },
        { name: "nextShipment", label: "Next Shipment Date (YYYY-MM-DD):", defaultValue: "2026-12-31 00:03:49"},
        { name: "shelfLife", label: "Shelf Life (YYYY-MM-DD):", defaultValue: "2026-12-31 00:03:49" },
      ],
    });

    if (!v) return;

    //submit new ingredient
    setBusyId("add");
    try {
      const { added } = await api("/manager/stock", {
        method: "POST",
        body: {
          inventoryId: Number(v.inventoryId),
          name: v.name,
          stock: Number(v.stock),
          minStock: Number(v.minStock),
          nextShipment: v.nextShipment,
          shelfLife: v.shelfLife,
          unitSize: parseFloat(v.unitSize),
        },
      });
      if (added) reload();
    } catch (e) {
      console.error("Error adding ingredient:", e);
      dbError(notify, "add ingredient", "The ingredient was not added.");
    } finally {
      setBusyId(null);
    }
  }

  return (
    <div>
      <div style={{ display: "flex", justifyContent: "center" }}>
        <h1 style={{ fontSize: "24px", fontWeight: "bold" }}>Ingredient Stock</h1>
      </div>

      <LoadBar loading={loading} error={error} hasData={items !== null} reload={reload}/>
      <button disabled={busyId === "add"} onClick={addIngredient} style={{ marginBottom: "20px" }}>Add Ingredient</button>

      <fieldset style={{ border: "1px solid #000", padding: "8px", marginBottom: "16px" }}>
        <legend>Stock Levels</legend>
        <div style={{ width: 20, height: 20, border: "1px solid #000", background: "#FFFFFF", display: "inline-block", marginRight: 8 }}></div>
        <label>Well Stocked</label>
        <div style={{ width: 20, height: 20, border: "1px solid #000", background: "#FFCC00", display: "inline-block", marginLeft: 16, marginRight: 8 }}></div>
        <label>Near Minimum Stock</label>
        <div style={{ width: 20, height: 20, border: "1px solid #000", background: "#FF3333", display: "inline-block", marginLeft: 16, marginRight: 8 }}></div>
        <label>Below Minimum Stock</label>
      </fieldset>

      <ul>
        {items?.map((i) => (
          <li key={i.inventoryId} className={ROW} style={{ background: stockColor(i) }}>
            <span className={INFO}>
              {`#${i.inventoryId} ${i.name}:\n- Stock: ${i.stock}\n- Minimum Stock: ${i.minStock}\n- Next Shipment: ${i.nextShipment}\n- Shelf Life: ${i.shelfLife}`}
            </span>
            <button disabled={busyId === i.inventoryId} onClick={() => changeStock(i)}>Change Stock</button>
          </li>
        ))}
      </ul>
    </div>
  );
}

/* ------------------------------ Bar charts (Items Sold / Product Usage) ------------------------------ */
function ChartTab({ headTitle, endpoint, title, rangePrefix, valueLabel, failure, notify, ask }) {
  const [chart, setChart] = useState({ title, rows: null });
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(null);

  const load = useCallback(async (range) => {
    const qs = range ? `?start=${encodeURIComponent(range.start)}&end=${encodeURIComponent(range.end)}` : "";
    setLoading(true);
    setError(null);
    try {
      const rows = await api(`/manager/${endpoint}${qs}`);
      setChart({
        title: range ? `${rangePrefix} From ${(range.start).slice(0, 10)} to ${(range.end).slice(0, 10)}` : title,
        rows: rows.map((r) => ({ label: r.label ?? `#${r.id}-${r.name} ${r.value}`, value: r.value })),
      });
    } catch {
      setError(null);
      notify(...(range ? failure : LOAD_FAILED));
    } finally {
      setLoading(false);
    }
  }, [endpoint]); // eslint-disable-line react-hooks/exhaustive-deps
  useEffect(() => { load(null); }, [load]);

  const [dateRange, setDateRange] = useState(null);

  function changePeriod(range) {
    setDateRange(range);

    //wait for both inputs
    if (!range) return;

    const start = `${range.start.toString()} 00:00:00`;
    const end = `${range.end.toString()} 23:59:59`;

    load({ start, end });
  }

  return (
    <><div>
      <div style={{ display: "flex", justifyContent: "center" }}>
        <h1 style={{ fontSize: "24px", fontWeight: "bold" }}>{headTitle}</h1>
      </div>

      <LoadBar loading={loading} error={error} hasData={chart.rows !== null} reload={() => load(null)}/>
      <div>
        <DateRangePicker label="Change Time Period" granularity="day" onChange={changePeriod}/>
        <button onClick={() => { setDateRange(null); load(null); }} style={{margin: "10px 0 0 10px"}}>Reset Time Period</button>
      </div>
      <div className={TOOLBAR}>
        <h2 className={TOOLBAR_TITLE}>{chart.title}</h2>
      </div>
      {chart.rows && (
        <div className="w-full" style={{ height: Math.max(320, chart.rows.length * 28 + 80) }}>
          <ResponsiveContainer>
            <BarChart data={chart.rows} layout="vertical" margin={{ left: 16, right: 24, bottom: 16, top: 16 }}>
              <CartesianGrid strokeDasharray="3 3" horizontal={false} />
              <XAxis type="number" allowDecimals={false} label={{ value: valueLabel, position: "insideBottom", offset: -8 }} />
              <YAxis type="category" dataKey="label" width={260} interval={0} tick={{ fontSize: 12 }} />
              <Tooltip />
              <Bar dataKey="value" fill="#D61927" />
            </BarChart>
          </ResponsiveContainer>
        </div>
      )}
    </div></>
  );
}

/* ------------------------------ Order History ------------------------------ */
function ReceiptsTab({ notify }) {
  const { data: rows, loading, error, reload, setData } = useApi("/manager/receipts", notify);
  const receipts = [];
  for (const r of rows ?? []) {
    let g = receipts.at(-1);
    if (!g || g.id !== r.receiptId) receipts.push((g = { id: r.receiptId, timestamp: r.timestamp, items: [] }));
    g.items.push(r);
  }
  return (
    <div>
      <div style={{ display: "flex", justifyContent: "center" }}>
        <h1 style={{ fontSize: "24px", fontWeight: "bold" }}>Order History</h1>
      </div>

      <LoadBar loading={loading} error={error} hasData={rows !== null} reload={reload} />

      {receipts.map((g) => (
        <details className="border border-[grey] rounded-[10px] mb-1.5 px-3 py-1.5" key={g.id} name="receipts">
          <summary className="cursor-pointer font-bold">Receipt {g.id}</summary>
          {g.items.map((r, i) => (
            <p className="my-1.5" key={i}>{`#${r.itemId} ${r.itemName}    x${r.quantity}    ${money(r.lineTotalCents)}`}</p>
          ))}
          <p className="my-1.5">Total: {money(g.items.reduce((s, r) => s + r.lineTotalCents, 0))}</p>
          <p className="my-1.5 text-[#666]">{g.timestamp}</p>
        </details>
      ))}

    </div>
  );
}

/* ------------------------------ X Report ------------------------------ */
function XReportTab({ notify }) {
  const [rows, setRows] = useState(null);
  useEffect(() => {
    let alive = true;
    const refresh = () =>
      api("/manager/x-report")
        .then((r) => alive && setRows(r))
        .catch(() => alive && notify("X Report Graph Update Failed", "The X report graph could not be updated.", "Please try again."));
    refresh();
    // Refresh at the top of every hour (replaces the Timeline pair).
    const now = new Date();
    const untilNextHour = (60 - now.getMinutes()) * 60_000 - now.getSeconds() * 1000 - now.getMilliseconds();
    let interval;
    const timeout = setTimeout(() => {
      refresh();
      interval = setInterval(refresh, 3_600_000);
    }, untilNextHour);
    return () => { alive = false; clearTimeout(timeout); clearInterval(interval); };
  }, []); // eslint-disable-line react-hooks/exhaustive-deps

  const data = rows?.map((r) => ({ label: `${r.hour}:00`, sales: r.orders, revenueCents: r.revenueCents }));
  return (
    <>
      <div style={{ display: "flex", justifyContent: "center" }}>
        <h1 style={{ fontSize: "24px", fontWeight: "bold" }}>X Report</h1>
      </div>
      <div className={TOOLBAR}><h2 className={TOOLBAR_TITLE}>Sales Per Hour</h2></div>
      {data && (
        <div className="w-full" style={{ height: 420 }}>
          <ResponsiveContainer>
            <LineChart data={data} margin={{ left: 8, right: 24, bottom: 24 }}>
              <CartesianGrid strokeDasharray="3 3" />
              <XAxis dataKey="label" label={{ value: "Hour of Operation", position: "insideBottom", offset: -12 }} />
              <YAxis allowDecimals={false} label={{ value: "Number of Sales", angle: -90, position: "insideLeft" }} />
              <Tooltip content={({ active, payload }) => {
                const p = active && payload?.[0]?.payload;
                return p ? (
                  <div className="bg-white border border-[grey] px-2.5 py-1.5"><strong>{p.label}</strong><br />Sales: {p.sales}<br />Revenue: {money(p.revenueCents)}</div>
                ) : null;
              }} />
              <Line type="monotone" dataKey="sales" stroke="#D61927" strokeWidth={2} />
            </LineChart>
          </ResponsiveContainer>
        </div>
      )}
    </>
  );
}

/* ------------------------------ Shell ------------------------------ */
export default function Manager({ onChangeView }) {
  const [tab, setTab] = useState(0);
  const [notice, setNotice] = useState(null);
  const [dialog, setDialog] = useState(null);

  const notify = useCallback((title, header, details) => { setNotice({ id: Date.now(), title, header, details });}, []);
  // Promise-based prompt: mirrors Dialog.showAndWait() so the tab code reads like the Java.
  const ask = (config) => new Promise((resolve) => setDialog({ ...config, resolve }));
  const closeDialog = (value) => { dialog.resolve(value); setDialog(null); };

  const tabs = [
    ["Menu Items", <MenuTab notify={notify} ask={ask} />],
    ["Ingredient Stock", <StockTab notify={notify} ask={ask} />],
    ["Product Usage", <ChartTab headTitle="Product Usage" endpoint="stock-usage" title="Products Used in Whole Time Period"
      rangePrefix="Stock Used" valueLabel="Product Used" notify={notify} ask={ask}
      failure={["Stock Graph Update Failed", "The stock graph could not be updated.", "Please enter valid dates."]} />],
    ["Order History", <ReceiptsTab notify={notify} />],
    ["Items Sold", <ChartTab headTitle="Items Sold" endpoint="sales" title="Items Sold in Whole Time Period"
      rangePrefix="Items Sold" valueLabel="Number Sold" notify={notify} ask={ask}
      failure={["Sales Graph Update Failed", "The sales graph could not be updated.", "Please enter valid dates."]} />],
    ["X Report", <XReportTab notify={notify} />],
  ];

  return (
    <div className="h-screen flex flex-col">
      <nav className="flex bg-brand" role="tablist">
        <div className="p-3">
          <img alt="Panda Express Logo" className="size-14"src={pandaImg}/>
        </div>
        {tabs.map(([name], i) => (
          <button className="bg-transparent border-0 rounded-none px-4 py-2.5 text-[20px] font-bold text-[#d89490] hover:text-white aria-selected:text-white aria-selected:shadow-[inset_0_-3px_#fff]" key={name} role="tab" aria-selected={tab === i} onClick={() => setTab(i)}>{name}</button>
        ))}
        <div className="ml-auto p-3"> 
          <button className="bg-transparent border-0 rounded-none px-4 py-2.5 text-[20px]
          font-bold text-[#d89490] hover:text-white aria-selected:text-white" onClick={onChangeView}>
            <LoginIcon alt="Login" className="size-10" fill="currentColor"/>
          </button> 
        </div>
      </nav>
      {/* key remounts the tab, so each tab loads fresh data when opened, like the original */}
      <main className="flex-1 overflow-auto p-3.5" key={tab}>{tabs[tab][1]}</main>

      {dialog && <FormDialog {...dialog} onSubmit={closeDialog} onCancel={() => closeDialog(null)} />}
      {notice && <Notice key={notice.id} notice={notice} onClose={() => setNotice(null)} />}
    </div>
  );
}