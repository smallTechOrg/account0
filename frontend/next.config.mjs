const backend = process.env.ACCOUNT0_BACKEND_URL || "http://127.0.0.1:8710";
/** @type {import('next').NextConfig} */
export default {
  distDir: process.env.ACCOUNT0_DIST_DIR || ".next",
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
