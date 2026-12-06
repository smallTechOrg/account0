package com.account0.gstpack;

import com.account0.zer0.Zer0ModeTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/** C20 in Zer0 mode: /api/ca/** is public (no session, cookie ignored); creating/revoking needs editor; links are tenant-scoped. */
class CaZer0ModeTest extends Zer0ModeTestBase {

    @Test void publicCaApiNeedsNoSessionAndWritesNeedEditor() throws Exception {
        String editor = signIn("u_ca_editor", "acme", "editor");
        HttpResponse<String> cr = call("POST", "/api/gst-pack/2026-09/share-links", editor, "{\"label\":\"CA firm\",\"expiresInDays\":14}");
        assertThat(cr.statusCode()).as(cr.body()).isEqualTo(200);
        JsonNode c = json(cr);
        assertThat(c.path("url").asText()).startsWith(PUBLIC_URL + "/ca/");
        String token = c.path("url").asText().substring((PUBLIC_URL + "/ca/").length());
        long id = c.path("id").asLong();
        assertThat(jdbc.queryForObject("SELECT created_by FROM ca_share_link WHERE id=?", String.class, id)).isEqualTo("u_ca_editor");
        assertThat(jdbc.queryForObject("SELECT actor FROM audit_log WHERE action='ca_link_create' AND entity_id=?", String.class, String.valueOf(id))).isEqualTo("u_ca_editor");

        // no cookie: the CA link works, the owner API does not
        HttpResponse<String> pub = call("GET", "/api/ca/" + token, null, null);
        assertThat(pub.statusCode()).as(pub.body()).isEqualTo(200);
        assertThat(json(pub).path("period").asText()).isEqualTo("2026-09");
        assertThat(pub.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(call("GET", "/api/gst-pack/2026-09", null, null).statusCode()).isEqualTo(401);
        assertThat(call("GET", "/api/gst-pack/2026-09/share-links", null, null).statusCode()).isEqualTo(401);
        assertThat(call("GET", "/api/ca/" + token + "/zip", null, null).statusCode()).isEqualTo(200);
        // a junk cookie or another tenant's session is ignored on /api/ca/** (the tenant comes from the link)
        assertThat(call("GET", "/api/ca/" + token, "junk-cookie-value", null).statusCode()).isEqualTo(200);
        String other = signIn("u_ca_other", "tenant-two", "admin");
        HttpResponse<String> viaOther = call("GET", "/api/ca/" + token, other, null);
        assertThat(viaOther.statusCode()).isEqualTo(200);
        assertThat(json(viaOther).path("period").asText()).isEqualTo("2026-09");
        assertThat(call("GET", "/api/ca/unknown-zer0-token", null, null).statusCode()).isEqualTo(404);

        // a viewer can list but not create or revoke
        String viewer = signIn("u_ca_viewer", "acme", "viewer");
        HttpResponse<String> vc = call("POST", "/api/gst-pack/2026-09/share-links", viewer, "{}");
        assertThat(vc.statusCode()).isEqualTo(403);
        assertThat(json(vc).path("error").asText()).contains("editor");
        assertThat(call("POST", "/api/gst-pack/share-links/" + id + "/revoke", viewer, null).statusCode()).isEqualTo(403);
        HttpResponse<String> vl = call("GET", "/api/gst-pack/2026-09/share-links", viewer, null);
        assertThat(vl.statusCode()).isEqualTo(200);
        assertThat(json(vl)).hasSize(1);
        assertThat(json(vl).get(0).path("createdBy").asText()).isEqualTo("u_ca_editor");
        assertThat(json(vl).get(0).path("accessCount").asInt()).isEqualTo(4);

        // another tenant neither sees nor revokes it
        assertThat(json(call("GET", "/api/gst-pack/2026-09/share-links", other, null))).isEmpty();
        assertThat(call("POST", "/api/gst-pack/share-links/" + id + "/revoke", other, null).statusCode()).isEqualTo(404);
        assertThat(call("GET", "/api/ca/" + token, null, null).statusCode()).isEqualTo(200);

        // the editor revokes → gone
        HttpResponse<String> rv = call("POST", "/api/gst-pack/share-links/" + id + "/revoke", editor, null);
        assertThat(rv.statusCode()).isEqualTo(200);
        assertThat(json(rv).path("status").asText()).isEqualTo("REVOKED");
        assertThat(jdbc.queryForObject("SELECT actor FROM audit_log WHERE action='ca_link_revoke' AND entity_id=?", String.class, String.valueOf(id))).isEqualTo("u_ca_editor");
        HttpResponse<String> gone = call("GET", "/api/ca/" + token, null, null);
        assertThat(gone.statusCode()).isEqualTo(410);
        assertThat(json(gone).path("error").asText()).isEqualTo("expired");
    }

    /** Raw request line (no client-side URI normalisation) → status code. */
    int rawGet(String rawPath) throws Exception {
        try (java.net.Socket sock = new java.net.Socket("127.0.0.1", port)) {
            sock.setSoTimeout(10_000);
            sock.getOutputStream().write(("GET " + rawPath + " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            sock.getOutputStream().flush();
            String status = new java.io.BufferedReader(new java.io.InputStreamReader(sock.getInputStream(), java.nio.charset.StandardCharsets.US_ASCII)).readLine();
            assertThat(status).as(rawPath).startsWith("HTTP/1.1 ");
            return Integer.parseInt(status.split(" ")[1]);
        }
    }

    @Test void dotSegmentsUnderTheCaPathDoNotReachTheOwnerApi() throws Exception {
        String editor = signIn("u_ca_dots", "acme", "editor");
        assertThat(call("POST", "/api/gst-pack/2026-11/share-links", editor, "{}").statusCode()).isEqualTo(200);   // the month exists for the owner
        for (String p : java.util.List.of("/api/ca/../gst-pack/2026-11", "/api/ca/%2e%2e/gst-pack/2026-11", "/api/ca/..;/gst-pack/2026-11",
                "/api/ca/x/../../gst-pack/2026-11/share-links"))
            assertThat(rawGet(p)).as(p).isNotEqualTo(200);
    }
}
