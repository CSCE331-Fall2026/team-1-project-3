const BUTTON_TWO = "bg-brand px-4 py-2 text-white hover:bg-brand2 border-none rounded-[5px]";
const VIEW_LABELS = { customer: "Customer", cashier: "Cashier", manager: "Manager", kitchen: "Kitchen" };

// Signed in page after logging in, a button for each view the role allows/Log out/Back.
// The username/password form is on the server (resources/templates/login.html)
export default function SignedIn({ user, allowedViews, onPick, onLogout, onBack }) {
  const viewButtons = [];
  for (const v of allowedViews) {
    viewButtons.push(<button className="px-[10px] py-[10px]" key={v} onClick={() => onPick(v)}>{VIEW_LABELS[v]}</button>);
  }

  return (
    <div>
      <main className="h-screen flex flex-col items-center justify-center gap-3">
          <h1 style={{ fontSize: "24px", fontWeight: "bold" }}>Welcome</h1>
          <p>Signed in as {user.name} ({user.perms})</p>
          <div className="grid grid-cols-2 gap-[5px] border-t border-gray-300 p-[15px] overflow-auto min-w-0">
            {viewButtons}
          </div>
          <button className={`${BUTTON_TWO} font-bold`} onClick={onLogout}>LOG OUT</button>
          <button className={`${BUTTON_TWO} font-bold`} onClick={onBack}>BACK</button>
      </main>
    </div>
  );
}
