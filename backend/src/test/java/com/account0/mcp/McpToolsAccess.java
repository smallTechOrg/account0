package com.account0.mcp;

import java.time.LocalDate;

/** Test access to package-private MCP helpers. */
public final class McpToolsAccess {
    private McpToolsAccess() {}
    public static String resolve(String month, LocalDate today) { return McpTools.resolveMonth(month, today); }
}
