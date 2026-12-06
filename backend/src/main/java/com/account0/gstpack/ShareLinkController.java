package com.account0.gstpack;

import com.account0.zer0.WebSessions;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** C20 owner side: /api/gst-pack/{period}/share-links and /api/gst-pack/share-links/{id}/revoke (writes need editor via SessionFilter). */
@RestController
@RequestMapping("/api/gst-pack")
public class ShareLinkController {
    private final ShareLinkService links;

    public ShareLinkController(ShareLinkService links) { this.links = links; }

    @PostMapping("/{period}/share-links")
    public Map<String, Object> create(@PathVariable String period, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest req) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return links.create(period, b.get("label"), b.get("expiresInDays"), actor(req));
    }

    @GetMapping("/{period}/share-links")
    public List<Map<String, Object>> list(@PathVariable String period) { return links.list(period); }

    @PostMapping("/share-links/{id}/revoke")
    public Map<String, Object> revoke(@PathVariable long id, HttpServletRequest req) { return links.revoke(id, actor(req)); }

    /** Zer0 session sub, else "local". */
    static String actor(HttpServletRequest req) {
        return req.getAttribute(WebSessions.REQUEST_ATTR) instanceof WebSessions.Session s && s.sub() != null ? s.sub() : "local";
    }
}
