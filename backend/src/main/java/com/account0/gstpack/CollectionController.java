package com.account0.gstpack;

import com.account0.common.ApiException;
import com.account0.zer0.DelegationStore;
import com.account0.zer0.WebSessions;
import com.account0.zer0.Zer0Properties;
import com.account0.zer0.Zer0Tokens;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** {@code POST /api/gst-pack/{period}/collect} and {@code GET /api/gst-pack/collections/{runId}} (P14 contract). */
@RestController
@RequestMapping("/api/gst-pack")
public class CollectionController {
    private final CollectionService collection;
    private final DelegationStore delegations;
    private final Zer0Properties props;

    public CollectionController(CollectionService collection, DelegationStore delegations, Zer0Properties props) {
        this.collection = collection; this.delegations = delegations; this.props = props;
    }

    @PostMapping("/{period}/collect")
    public Map<String, Object> collect(@PathVariable String period, HttpServletRequest req) {
        PackIngestService.checkPeriod(period);
        if (!props.enabled()) throw new ApiException(HttpStatus.UNAUTHORIZED, "Collect month needs Zer0 sign-in (ACCOUNT0_ZER0_ISSUER is not set)");
        WebSessions.Session s = (WebSessions.Session) req.getAttribute(WebSessions.REQUEST_ATTR);
        if (s == null) throw new ApiException(HttpStatus.UNAUTHORIZED, "Sign in required");
        if (!Zer0Tokens.atLeast(s.role(), "editor"))
            throw new ApiException(HttpStatus.FORBIDDEN, "Collect month needs the editor role in account0 (you are " + s.role() + "). Ask a Zer0 admin.");
        if (!collection.configured()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, CollectionService.NOT_CONFIGURED);
        var delegation = delegations.get(s.hash());
        if (delegation == null) throw new ApiException(HttpStatus.CONFLICT, CollectionService.NO_DELEGATION);
        return Map.of("runId", collection.start(period, "UI", s.sub(), delegation));
    }

    @GetMapping("/collections/{runId}")
    public Map<String, Object> run(@PathVariable long runId) { return collection.run(runId); }
}
