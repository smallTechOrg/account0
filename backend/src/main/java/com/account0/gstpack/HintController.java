package com.account0.gstpack;

import com.account0.zer0.WebSessions;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * C21: dismiss a gap hint and the per-tenant expected-documents list. Literal paths (/expected-docs) win over
 * PackController's {@code GET /{period}} in Spring's pattern ordering (asserted by ExpectedDocsTest).
 */
@RestController
@RequestMapping("/api/gst-pack")
public class HintController {
    private final GapHintService hints;
    private final ExpectedDocs expected;

    public HintController(GapHintService hints, ExpectedDocs expected) { this.hints = hints; this.expected = expected; }

    @PostMapping("/{period}/hints/{hintKey}/dismiss")
    public Map<String, Object> dismiss(@PathVariable String period, @PathVariable String hintKey, HttpServletRequest req) {
        WebSessions.Session s = (WebSessions.Session) req.getAttribute(WebSessions.REQUEST_ATTR);
        hints.dismiss(period, hintKey, s != null && s.sub() != null ? s.sub() : "local");
        return Map.of("ok", true);
    }

    @GetMapping("/expected-docs")
    public List<Map<String, Object>> expectedDocs() { return expected.list().stream().map(ExpectedDocs.Entry::json).toList(); }

    @PostMapping("/expected-docs")
    public Map<String, Object> create(@RequestBody(required = false) Map<String, Object> body) { return expected.create(body).json(); }

    @PostMapping("/expected-docs/{key}/enabled")
    public Map<String, Object> enabled(@PathVariable String key, @RequestBody(required = false) Map<String, Object> body) {
        return expected.setEnabled(key, body).json();
    }

    @DeleteMapping("/expected-docs/{key}")
    public Map<String, Object> delete(@PathVariable String key) { expected.delete(key); return Map.of("ok", true); }
}
