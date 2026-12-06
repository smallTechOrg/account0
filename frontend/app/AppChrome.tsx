"use client";
import type { ReactNode } from "react";
import { usePathname } from "next/navigation";
import { isPublicCaPath } from "@/lib/gstpack";

/**
 * App shell: side nav (with the sign-in header) + main. The public CA page (/ca/*) renders bare — no nav, no
 * AccountMenu (so no /api/auth/me call) and nothing that could redirect a CA to /login.
 */
export function AppChrome({ nav, toasts, children }: { nav: ReactNode; toasts: ReactNode; children: ReactNode }) {
  const pathname = usePathname();
  if (isPublicCaPath(pathname)) {
    return (
      <div className="public-shell">
        <main className="public-main">{children}</main>
        {toasts}
      </div>
    );
  }
  return (
    <div className="shell">
      {nav}
      <main>{children}</main>
      {toasts}
    </div>
  );
}
