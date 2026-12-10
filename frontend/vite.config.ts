/// <reference types="vitest/config" />
import { defineConfig, loadEnv } from "vite";
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";
import { fileURLToPath, URL } from "node:url";

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), "VITE_");
  const backend = env.VITE_BACKEND_URL ?? "http://localhost:8080";
  return {
    plugins: [react(), tailwindcss()],
    resolve: {
      alias: { "@": fileURLToPath(new URL("./src", import.meta.url)) },
    },
    server: {
      port: 5173,
      strictPort: true,
      // Same paths nginx proxies in containers. /internal is deliberately NOT proxied.
      proxy: {
        "/api": { target: backend, changeOrigin: true },
        "/actuator/health": { target: backend, changeOrigin: true },
      },
    },
    test: {
      environment: "node",
      include: ["test/**/*.test.ts"],
    },
  };
});
