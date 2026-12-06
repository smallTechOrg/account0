package com.account0.gstpack;

import com.account0.common.ApiException;
import com.account0.common.Tenant;
import com.account0.zer0.TokenExchangeClient;
import com.account0.zer0.Zer0Tokens;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * "Collect month" (C17): starts a run (or returns the RUNNING one — one per tenant + month) and hands it to
 * {@link CollectionWorker}. The run needs a Zer0 delegation: the session's (UI, 12 h) or one exchanged from the MCP
 * identity (Slack, 30 min).
 */
@Service
public class CollectionService {
    private static final Logger log = LoggerFactory.getLogger(CollectionService.class);
    public static final String NOT_CONFIGURED = "Collect month is not configured (ACCOUNT0_INBOX0_MCP_URL)";
    public static final String NO_DELEGATION = "Sign out and in again to allow collection";

    private final CollectionRuns runs;
    private final CollectionWorker worker;
    private final String inbox0Url, inbox0Token;

    public CollectionService(CollectionRuns runs, CollectionWorker worker,
                             @Value("${account0.inbox0.mcp-url:}") String inbox0Url, @Value("${account0.inbox0.mcp-token:}") String inbox0Token) {
        this.runs = runs; this.worker = worker;
        this.inbox0Url = inbox0Url == null ? "" : inbox0Url.trim();
        this.inbox0Token = inbox0Token == null ? "" : inbox0Token.trim();
    }

    public boolean configured() { return !inbox0Url.isEmpty() && !inbox0Token.isEmpty(); }

    /** Why this person cannot collect (plain reason), or null when they can. Order: role, configuration, delegation. */
    public String refusalFor(String role, boolean hasDelegation) {
        if (!Zer0Tokens.atLeast(role, "editor")) return "Collect month needs the editor role in account0 (you are " + role + "). Ask a Zer0 admin.";
        if (!configured()) return NOT_CONFIGURED;
        if (!hasDelegation) return NO_DELEGATION;
        return null;
    }

    /**
     * Starts a run for the current tenant, or returns the RUNNING run of that month. The delegation is used only by the
     * worker, never stored on the run.
     */
    public synchronized long start(String period, String trigger, String sub, TokenExchangeClient.Issued delegation) {
        PackIngestService.checkPeriod(period);
        if (!configured()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, NOT_CONFIGURED);
        if (delegation == null || !Instant.now().isBefore(delegation.expiresAt())) throw new ApiException(HttpStatus.CONFLICT, NO_DELEGATION);
        Long running = runs.runningId(period);
        if (running != null && worker.isActive(running)) return running;
        if (running != null) runs.finish(running, "INTERRUPTED", "This run stopped without finishing — started again");
        long id;
        try { id = runs.insert(period, trigger, sub); }
        catch (DataIntegrityViolationException e) {   // another process/thread won the race: show its run
            Long other = runs.runningId(period);
            if (other != null) return other;
            throw e;
        }
        log.info("gstpack.collect run={} tenant={} period={} trigger={} sub={} decision=start", id, Tenant.current(), period, trigger, sub);
        worker.submit(id, Tenant.current(), period, delegation, inbox0Url, inbox0Token);
        return id;
    }

    public Map<String, Object> run(long id) { return runs.json(id); }

    /** Waits until the run has passed its first Zer0 exchange (so a refused link is visible at once), then until it ends or {@code wait} passes. */
    public Map<String, Object> await(long id, Duration wait) throws InterruptedException {
        worker.awaitAuth(id, Duration.ofSeconds(20));
        Instant until = Instant.now().plus(wait);
        Map<String, Object> r = runs.json(id);
        while ("RUNNING".equals(r.get("status")) && Instant.now().isBefore(until)) {
            Thread.sleep(250);
            r = runs.json(id);
        }
        return r;
    }
}
