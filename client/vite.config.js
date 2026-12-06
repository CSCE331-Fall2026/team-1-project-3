import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";
import svgr from "vite-plugin-svgr";

const backend = "http://localhost:3001";

export default defineConfig({
  plugins: [react(), tailwindcss(), svgr()],
  // /oauth2, /login, /logout are the login pages on the spring server
  server: { proxy: { "/api": backend, "/oauth2": backend, "/login": backend, "/logout": backend } },
});
