// Backend origin for the rewrites. Local dev: the Spring Boot backend on 127.0.0.1:8710 (unchanged default).
// Gates point it at their own backend; the Cloud Run image builds with the default (the JVM in the same container).
// Note: rewrites are compiled at `next build` time, so for the standalone server set it before building.
const backend = (process.env.ACCOUNT0_BACKEND_URL || "http://127.0.0.1:8710").replace(/\/+$/, "");
/** @type {import('next').NextConfig} */
export default {
  distDir: process.env.ACCOUNT0_DIST_DIR || ".next",
  // P15: self-contained server (`node .next/standalone/server.js`) for the Cloud Run image (Dockerfile).
  output: "standalone",
  experimental: {
    // Proxied backend calls (uploads, ZIP downloads, month collection) may take longer than Next's 30 s default.
    proxyTimeout: 900_000,
  },
  async rewrites() {
    return [
      { source: "/api/:path*", destination: `${backend}/api/:path*` },
      { source: "/health", destination: `${backend}/health` },
      // Zer0 sign-in (/auth/zer0/login, /auth/zer0/callback) and the MCP endpoint for Zer0/Slack (P14)
      { source: "/auth/:path*", destination: `${backend}/auth/:path*` },
      { source: "/mcp", destination: `${backend}/mcp` },
    ];
  },
};
