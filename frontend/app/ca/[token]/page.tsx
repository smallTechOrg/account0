import type { Metadata } from "next";
import { CaMonth } from "../CaMonth";

// The CA's read-only month view (C20). Public: no sign-in. Never indexed, never leaks the token via Referer.
export const metadata: Metadata = {
  title: "GST month pack — shared with you",
  robots: { index: false, follow: false, nocache: true },
  referrer: "no-referrer",
};

export default function CaPage() {
  return <CaMonth />;
}
