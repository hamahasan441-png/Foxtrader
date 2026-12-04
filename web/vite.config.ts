import path from "node:path";
import { defineConfig, type ViteDevServer } from "vite";
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";

const FRAMES = new Set(["M1", "M5", "M15", "H1", "H4", "D1"]);

function marketApi(): { name: string; configureServer: (server: ViteDevServer) => void } {
  return {
    name: "dukascopy-market-api",
    configureServer(server) {
      server.middlewares.use(async (req, res, next) => {
        const raw = req.url ?? "";
        if (!raw.startsWith("/api/market") && !raw.startsWith("/api/sentiment")) {
          next();
          return;
        }
        if (raw.startsWith("/api/sentiment")) {
          const backend = process.env.FOX_BACKEND_URL?.replace(/\/$/, "");
          if (backend) {
            try {
              const target = new URL(raw, "http://127.0.0.1");
              const proxied = await fetch(`${backend}/api/v1/sentiment${target.search}`);
              const body = await proxied.text();
              res.statusCode = proxied.status;
              res.setHeader("content-type", "application/json");
              res.end(body);
            } catch (error) {
              res.statusCode = 502;
              res.setHeader("content-type", "application/json");
              res.end(
                JSON.stringify({
                  error: error instanceof Error ? error.message : "Sentiment backend is not reachable",
                }),
              );
            }
            return;
          }
          try {
            const mod = (await server.ssrLoadModule("/server/sentiment.server.ts")) as {
              readBoard: () => Promise<unknown>;
            };
            const board = await mod.readBoard();
            res.statusCode = 200;
            res.setHeader("content-type", "application/json");
            res.end(JSON.stringify(board));
          } catch (error) {
            res.statusCode = 200;
            res.setHeader("content-type", "application/json");
            res.end(
              JSON.stringify({
                status: {
                  status: "error",
                  message: error instanceof Error ? error.message : "Sentiment scan failed",
                  lastSuccessAt: null,
                  lastAttemptAt: new Date().toISOString(),
                  symbolCount: 0,
                  source: "",
                  ageSec: null,
                },
                rows: [],
                events: [],
                log: [],
              }),
            );
          }
          return;
        }
        const url = new URL(raw, "http://127.0.0.1");
        const symbol = (url.searchParams.get("symbol") ?? "").trim().toUpperCase();
        const timeframe = (url.searchParams.get("timeframe") ?? "").trim().toUpperCase();
        try {
          if (!FRAMES.has(timeframe)) throw new Error("Unknown timeframe");
          const mod = (await server.ssrLoadModule("/server/dukascopy.server.ts")) as {
            loadDukascopy: (
              symbol: string,
              timeframe: "M1" | "M5" | "M15" | "H1" | "H4" | "D1",
            ) => Promise<{ candles: unknown[]; error: string | null }>;
          };
          const result = await mod.loadDukascopy(
            symbol,
            timeframe as "M1" | "M5" | "M15" | "H1" | "H4" | "D1",
          );
          res.statusCode = 200;
          res.setHeader("content-type", "application/json");
          res.end(JSON.stringify(result));
        } catch (error) {
          res.statusCode = 200;
          res.setHeader("content-type", "application/json");
          res.end(
            JSON.stringify({
              candles: [],
              error: error instanceof Error ? error.message : "Dukascopy request failed",
            }),
          );
        }
      });
    },
  };
}

export default defineConfig({
  plugins: [react(), tailwindcss(), marketApi()],
  resolve: {
    alias: {
      "@": path.resolve(import.meta.dirname, "src"),
    },
  },
  server: {
    host: "0.0.0.0",
    port: 5173,
  },
});
