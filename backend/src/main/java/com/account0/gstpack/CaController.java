package com.account0.gstpack;

import com.account0.common.ApiException;
import com.account0.common.Tenant;
import com.account0.company.CompanyService;
import com.account0.documents.DocumentService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * C20 public CA API (no login): the read-only month view, the month ZIP and single included documents of the link's
 * month, run as the link's tenant. Unknown token → 404, expired/revoked → 410; neither is logged. Successful requests
 * are logged to ca_share_access (VIEW / DOWNLOAD / DOCUMENT). Response headers + rate limit: {@link CaRateLimiter}.
 */
@RestController
@RequestMapping("/api/ca")
public class CaController {
    /** Item keys never shown to the CA. */
    static final Set<String> HIDDEN_ITEM_KEYS = Set.of("invoiceId", "invoiceStatus", "documentId", "filename", "sources");
    /** Source keys shown to the CA (whitelist: no mailbox, email link, subject, uploader or from-address). */
    static final List<String> SOURCE_KEYS = List.of("kind", "emailDate", "collectedAt", "fetchSource", "linkHost");

    private final ShareLinkService links;
    private final PackViewService view;
    private final PackZipService zip;
    private final DocumentService docs;
    private final CompanyService company;
    private final JdbcTemplate jdbc;

    public CaController(ShareLinkService links, PackViewService view, PackZipService zip, DocumentService docs, CompanyService company, JdbcTemplate jdbc) {
        this.links = links; this.view = view; this.zip = zip; this.docs = docs; this.company = company; this.jdbc = jdbc;
    }

    /** A usable link, or the 404 / 410 response to send instead. */
    private record Resolved(ShareLinkService.Link link, ResponseEntity<Object> refusal) {}

    private Resolved resolve(String token) throws Exception {
        ShareLinkService.Link l = links.find(token);
        if (l == null) return new Resolved(null, ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON).body(Map.of("error", "not found")));
        if (!links.usable(l)) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "expired");
            body.put("company", Tenant.callAs(l.tenantId(), this::legalName));
            return new Resolved(null, ResponseEntity.status(HttpStatus.GONE).contentType(MediaType.APPLICATION_JSON).body(body));
        }
        return new Resolved(l, null);
    }

    private String legalName() {
        try {
            Object n = company.get().get("legal_name");
            return n == null || n.toString().isBlank() ? null : n.toString();
        } catch (org.springframework.dao.EmptyResultDataAccessException e) { return null; }
    }

    @GetMapping("/{token}")
    public ResponseEntity<Object> month(@PathVariable String token, HttpServletRequest req) throws Exception {
        Resolved r = resolve(token);
        if (r.refusal() != null) return r.refusal();
        ShareLinkService.Link l = r.link();
        Map<String, Object> v = Tenant.callAs(l.tenantId(), () -> view.month(l.period()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", l.period());
        out.put("company", v.get("company"));
        Map<String, Object> link = new LinkedHashMap<>(); link.put("label", l.label()); link.put("expiresAt", l.expiresAt());
        out.put("link", link);
        out.put("in", caItems(v.get("in"), token));
        out.put("out", caItems(v.get("out"), token));
        out.put("totals", v.get("totals"));
        Map<String, Object> gs = new LinkedHashMap<>();
        if (v.get("gstSummary") instanceof Map<?, ?> s)
            for (String k : List.of("paidPaise", "collectedPaise", "differencePaise", "rcm", "missingInr")) gs.put(k, s.get(k));
        out.put("gstSummary", gs);
        links.logAccess(l.id(), CaRateLimiter.clientIp(req), req.getHeader("User-Agent"), "VIEW");
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(out);
    }

    @GetMapping("/{token}/zip")
    public ResponseEntity<Object> zip(@PathVariable String token, HttpServletRequest req) throws Exception {
        Resolved r = resolve(token);
        if (r.refusal() != null) return r.refusal();
        ShareLinkService.Link l = r.link();
        PackZipService.Zip z = Tenant.callAs(l.tenantId(), () -> zip.build(l.period()));
        links.logAccess(l.id(), CaRateLimiter.clientIp(req), req.getHeader("User-Agent"), "DOWNLOAD");
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(z.filename()).build().toString())
                .body(z.bytes());
    }

    @GetMapping("/{token}/items/{itemId}/document")
    public ResponseEntity<Object> document(@PathVariable String token, @PathVariable String itemId, HttpServletRequest req) throws Exception {
        Resolved r = resolve(token);
        if (r.refusal() != null) return r.refusal();
        ShareLinkService.Link l = r.link();
        long id;
        try { id = Long.parseLong(itemId); } catch (NumberFormatException e) { throw new ApiException(HttpStatus.NOT_FOUND, "not found"); }
        Object[] file = Tenant.callAs(l.tenantId(), () -> {
            List<Long> doc = jdbc.queryForList("""
                    SELECT document_id FROM gst_pack_item WHERE tenant_id=? AND id=? AND period=? AND direction IN ('IN','OUT') AND status='INCLUDED'""",
                    Long.class, Tenant.current(), id, l.period());
            if (doc.isEmpty()) return null;
            Map<String, Object> d = docs.get(doc.get(0));
            byte[] bytes;
            try { bytes = docs.bytes(doc.get(0)); } catch (java.nio.file.NoSuchFileException e) { return null; }
            return new Object[]{d.get("mime"), d.get("filename"), bytes};
        });
        if (file == null) throw new ApiException(HttpStatus.NOT_FOUND, "not found");
        links.logAccess(l.id(), CaRateLimiter.clientIp(req), req.getHeader("User-Agent"), "DOCUMENT");
        return ResponseEntity.ok().contentType(file[0] == null ? MediaType.APPLICATION_OCTET_STREAM : MediaType.parseMediaType((String) file[0]))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename((String) file[1], StandardCharsets.UTF_8).build().toString())
                .body(file[2]);
    }

    /** Owner items → CaItems: internal ids and email details removed, sources labelled, documentUrl for INCLUDED rows. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> caItems(Object items, String token) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(items instanceof List<?> list)) return out;
        for (Object o : list) {
            Map<String, Object> it = (Map<String, Object>) o;
            Map<String, Object> m = new LinkedHashMap<>();
            for (var e : it.entrySet()) if (!HIDDEN_ITEM_KEYS.contains(e.getKey())) m.put(e.getKey(), e.getValue());
            List<Map<String, Object>> srcs = new ArrayList<>();
            if (it.get("sources") instanceof List<?> sl) for (Object so : sl) {
                Map<String, Object> s = (Map<String, Object>) so;
                Map<String, Object> x = new LinkedHashMap<>();
                for (String k : SOURCE_KEYS) x.put(k, s.get(k));
                x.put("label", "GMAIL".equals(s.get("kind")) ? "Gmail" : "Manual");
                srcs.add(x);
            }
            m.put("sources", srcs);
            m.put("documentUrl", "INCLUDED".equals(it.get("status")) ? "/api/ca/" + token + "/items/" + it.get("id") + "/document" : null);
            out.add(m);
        }
        return out;
    }
}
