"use client";
import { useEffect, useState } from "react";
import { loadMe } from "./api";
import type { Me } from "./auth";

/** undefined while loading, null when it could not be read, else the signed-in state. */
export function useMe(): Me | null | undefined {
  const [me, setMe] = useState<Me | null | undefined>(undefined);
  useEffect(() => {
    let live = true;
    loadMe().then((m) => { if (live) setMe(m); });
    return () => { live = false; };
  }, []);
  return me;
}
