import { useEffect, useMemo, useState } from "react";
import {
  api, CATEGORY, MEAL_SIZES, money,
  singleLine, mealLine, lineTotal, describeLine, checkoutLines, checkoutKey, checkoutResult,
} from "./lib.js";
import { startLogin } from "./auth.js";
import { Notice } from "./ui.jsx";
import LoginIcon from './resources/login_icon.svg?react';
import pandaImg from './resources/PandaExpress.png';

const LOCATION_ID = 1;

const COL = "flex flex-col gap-[5px] border border-[grey] p-[15px] overflow-auto min-w-0";
const COL_TITLE = "p-2.5 text-[22px] text-center font-bold";
const SELECTED = "border-2 border-brand font-bold";

export default function Cashier({ onChangeView }) {
  const [menu, setMenu] = useState([]);
  const [menuStatus, setMenuStatus] = useState("loading"); // loading | ready | error
  const [selectedSize, setSelectedSize] = useState(null);
  const [pendingMains, setPendingMains] = useState([]);
  const [pendingSide, setPendingSide] = useState(null);
  const [cartLines, setCartLines] = useState([]);
  // idle | inProgress | uncertain (replaces checkoutInProgress / checkoutOutcomeUncertain)
  const [checkoutState, setCheckoutState] = useState("idle");
  const [notice, setNotice] = useState(null);

  const say = (title, header, details) => setNotice({ id: Date.now(), title, header, details });
  const locked = checkoutState !== "idle";
  const total = useMemo(() => cartLines.reduce((sum, l) => sum + lineTotal(l), 0), [cartLines]);

  // runQuery/loadBoxes/loadBoxesFail. Aborting on unmount replaces `controllerActive`.
  useEffect(() => {
    const controller = new AbortController();
    api("/menu", { signal: controller.signal })
      .then((rows) => {
        setMenu(rows);
        setMenuStatus("ready");
      })
      .catch((err) => {
        if (err.name === "AbortError") return;
        setMenuStatus("error");
        say("Menu Load Failed", "The menu could not be loaded.",
          "Please check the database connection and try again.");
      });
    return () => controller.abort();
  }, []);

  // Highlights are derived from state, so clearHighlights() disappears.
  const isSelected = (r) =>
    (r.categoryId === CATEGORY.MAIN && pendingMains.some((m) => m.itemId === r.itemId)) ||
    (r.categoryId === CATEGORY.SIDE && pendingSide?.itemId === r.itemId);

  const resetPending = () => {
    setPendingMains([]);
    setPendingSide(null);
  };

  const selectSize = (size) => {
    setSelectedSize((cur) => (cur === size ? null : size));
    resetPending();
  };

  const addToCart = (line) =>
    setCartLines((lines) => {
      const i = line.key === null ? -1 : lines.findIndex((l) => l.key === line.key);
      if (i === -1) return [...lines, line];
      return lines.map((l, j) => (j === i ? { ...l, quantity: l.quantity + 1 } : l));
    });

  const pressMenuItem = (record) => {
    if (!selectedSize || record.categoryId === CATEGORY.DRINK) return addToCart(singleLine(record));
    const needed = MEAL_SIZES[selectedSize].mains;
    let mains = pendingMains;
    let side = pendingSide;
    if (record.categoryId === CATEGORY.MAIN) {
      if (mains.length < needed) mains = [...mains, record];
      else if (needed === 1) mains = [...mains.slice(1), record]
    }
    if (record.categoryId === CATEGORY.SIDE) side = record;

    if (mains.length === needed && side) {
      addToCart(mealLine(selectedSize, mains, side));
      setSelectedSize(null); // the original calls selectSize(selectedSize), which toggles it off
      resetPending();
    } else {
      setPendingMains(mains);
      setPendingSide(side);
    }
  };

  const changeQuantity = (id, delta) =>
    setCartLines((lines) =>
      lines.map((l) => (l.id === id ? { ...l, quantity: l.quantity + delta } : l)).filter((l) => l.quantity >= 1)
    );
  const removeLine = (id) => setCartLines((lines) => lines.filter((l) => l.id !== id));

  const confirmCheckout = async () => {
    if (!cartLines.length || locked) return;
    setCheckoutState("inProgress");
    const uncertain = () => {
      say("Checkout Status Unknown", "The order status could not be confirmed.",
        "Do not retry. Verify the receipt with a manager before submitting another order.");
      setCheckoutState("uncertain"); // stays locked, like the original
    };
    // #58/#96/#97: status-aware outcome, same key on retry, and staff orders need a live login
    let result;
    try {
      const { outcome } = await api("/checkout", {
        method: "POST",
        auth: true,
        // AI generated, fixes from Pablo's review on PR #69, the server gets the user from the login token now
        body: {
          locationId: LOCATION_ID,
          checkoutKey: checkoutKey(cartLines),
          staff: true,
          lines: checkoutLines(cartLines),
        },
      });
      result = checkoutResult(outcome);
    } catch (err) {
      result = checkoutResult(null, err);
    }
    if (result === "UNCERTAIN") return uncertain();
    if (result === "SUCCESS") {
      setCartLines([]);
      say("Order Complete", null, "Order recorded successfully.");
    } else if (result === "SESSION") {
      // the redirect drops the cart, but nothing was recorded, so the order can be rung up again after login
      window.alert("Your login expired, so the order was NOT recorded. Log in again, then ring it up again.");
      startLogin();
      return;
    } else {
      say("Checkout Failed", "The order was not recorded.", "Please verify inventory and try again.");
    }
    setCheckoutState("idle");
  };

  const column = (category, label) => (
    <section className={COL}>
      <h2 className={COL_TITLE}>{label}</h2>
      {menu.filter((r) => r.categoryId === category).map((r) => (
        <button key={r.itemId} className={isSelected(r) ? SELECTED : ""} onClick={() => pressMenuItem(r)}>
          {r.name}
        </button>
      ))}
    </section>
  );

  return (
    <div className="flex flex-col items-center gap-2 h-screen [&_button]:text-[20px] [&_button]:min-h-[30px]">
      
      <nav className="flex w-full bg-brand" role="tablist">
        <div className="p-3">
          <img alt="Panda Express Logo" className="size-14"src={pandaImg}/>
        </div>
        <div className="ml-auto p-3">
          <button className="bg-transparent border-0 rounded-none px-4 py-2.5 text-[20px] 
            font-bold text-[#d89490] hover:text-white aria-selected:text-white" onClick={onChangeView}>
            <LoginIcon alt="Login" className="size-10" fill="currentColor"/>
          </button> 
        </div>
      </nav>

      <div style={{ display: "flex", justifyContent: "center" }}>
        <h1 style={{ fontSize: "24px", fontWeight: "bold" }}>Cashier View</h1>
      </div>

      <div className="grid grid-cols-[repeat(4,1fr)_300px] w-full flex-1 min-h-0">
        <section className={COL}>
          <h2 className={COL_TITLE}>Size</h2>
          {Object.entries(MEAL_SIZES).map(([size, { label }]) => (
            <button key={size} className={selectedSize === size ? SELECTED : ""} onClick={() => selectSize(size)}>
              {label}
            </button>
          ))}
        </section>

        {/* <fieldset disabled> replaces the four setDisable(true) calls */}
        <fieldset className="contents" disabled={locked}>
          {column(CATEGORY.MAIN, "Mains")}
          {column(CATEGORY.SIDE, "Sides")}
          {column(CATEGORY.DRINK, "Drinks")}
        </fieldset>

        <aside className="flex flex-col gap-[5px] min-h-0">
          <fieldset className={`${COL} flex-1 items-stretch`} disabled={locked}>
            {menuStatus === "ready" && <h3 className="mt-2.5 text-[22px] font-bold">Total Price: {money(total)}</h3>}
            {cartLines.map((line) => (
              <div className="flex gap-[5px] items-center" key={line.id}>
                {/* Unchecking removes the line, as in the original */}
                <button className="border-none text-gray-500 hover:text-black" onClick={() => removeLine(line.id)}>x</button>
                <label className="flex-1 text-[20px]">
                  {describeLine(line)}
                </label>
                <button className="" onClick={() => changeQuantity(line.id, -1)}>-</button>
                <button onClick={() => changeQuantity(line.id, 1)}>+</button>
              </div>
            ))}
          </fieldset>
          <button disabled={locked || menuStatus === "loading" || !cartLines.length} onClick={confirmCheckout}>
            Checkout
          </button>
        </aside>
      </div>

      {notice && <Notice key={notice.id} notice={notice} onClose={() => setNotice(null)} />}
    </div>
  );
}
