package com.account0.common;

import java.util.concurrent.Callable;

/**
 * The current tenant. Request threads: set by {@code zer0.SessionFilter} from the session (Zer0 mode); unset = tenant 1
 * (local single-tenant mode, the folder watcher and the C15 Google pollers). Background work runs inside
 * {@link #runAs} with the tenant stored on its row.
 */
public final class Tenant {
    public static final long DEFAULT = 1L;
    private static final ThreadLocal<Long> CURRENT = new ThreadLocal<>();
    private Tenant() {}

    public static long current() { Long t = CURRENT.get(); return t == null ? DEFAULT : t; }

    /** Request scope: set by SessionFilter, always paired with {@link #clear()} in a finally block. */
    public static void set(long tenantId) { CURRENT.set(tenantId); }
    public static void clear() { CURRENT.remove(); }

    public static void runAs(long tenantId, Runnable r) {
        Long prev = CURRENT.get();
        CURRENT.set(tenantId);
        try { r.run(); }
        finally { if (prev == null) CURRENT.remove(); else CURRENT.set(prev); }
    }

    public static <T> T callAs(long tenantId, Callable<T> c) throws Exception {
        Long prev = CURRENT.get();
        CURRENT.set(tenantId);
        try { return c.call(); }
        finally { if (prev == null) CURRENT.remove(); else CURRENT.set(prev); }
    }
}
