package com.account0.gstpack;

import com.account0.common.ApiException;
import com.account0.documents.DocumentService;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** /api/gst-pack/** (architecture.md › GST month pack › API). */
@RestController
@RequestMapping("/api/gst-pack")
public class PackController {
    private final PackIngestService ingest;
    private final PackViewService view;
    private final PackZipService zip;
    private final PackRepository repo;
    private final DocumentService docs;

    public PackController(PackIngestService ingest, PackViewService view, PackZipService zip, PackRepository repo, DocumentService docs) {
        this.ingest = ingest; this.view = view; this.zip = zip; this.repo = repo; this.docs = docs;
    }

    @GetMapping("/months")
    public List<Map<String, Object>> months() { return view.months(); }

    @PostMapping(value = "/{period}/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> upload(@PathVariable String period, MultipartHttpServletRequest req) throws Exception {
        PackIngestService.checkPeriod(period);
        List<MultipartFile> files = new ArrayList<>();
        for (String field : List.of("files", "files[]")) {
            List<MultipartFile> l = req.getMultiFileMap().get(field);
            if (l != null) files.addAll(l);
        }
        if (files.isEmpty()) throw ApiException.bad("no files (multipart field 'files')");
        List<PackIngestService.UploadFile> up = new ArrayList<>();
        for (MultipartFile f : files) up.add(new PackIngestService.UploadFile(Objects.requireNonNullElse(f.getOriginalFilename(), "upload"), f.getContentType(), f.getBytes()));
        return ingest.upload(period, up);
    }

    @GetMapping("/{period}")
    public Map<String, Object> month(@PathVariable String period) { return view.month(period); }

    @GetMapping("/{period}/zip")
    public ResponseEntity<byte[]> zip(@PathVariable String period) throws Exception {
        PackIngestService.checkPeriod(period);
        PackZipService.Zip z = zip.build(period);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(z.filename()).build().toString())
                .body(z.bytes());
    }

    @PostMapping("/items/{id}/exclude")
    public Map<String, Object> exclude(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        Object r = body == null ? null : body.get("reason");
        return view.item(ingest.exclude(id, r == null ? null : r.toString()));
    }

    @PostMapping("/items/{id}/restore")
    public Map<String, Object> restore(@PathVariable long id) { return view.item(ingest.restore(id)); }

    @PostMapping("/items/{id}/include")
    public Map<String, Object> include(@PathVariable long id) { return view.item(ingest.include(id)); }

    @PostMapping("/items/{id}/direction")
    public Map<String, Object> direction(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        Object d = body == null ? null : body.get("direction");
        return view.item(ingest.setDirection(id, d == null ? null : d.toString()));
    }

    @PatchMapping("/items/{id}/fx")
    public Map<String, Object> fx(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        Object r = body == null ? null : body.get("fxRate");
        return view.item(ingest.setFx(id, r == null ? null : r.toString()));
    }

    @PostMapping("/items/{id}/retry")
    public Map<String, Object> retry(@PathVariable long id) { ingest.retry(id); return Map.of("ok", true); }

    @GetMapping("/items/{id}/document")
    public ResponseEntity<byte[]> document(@PathVariable long id) throws java.io.IOException {
        long docId = ((Number) repo.item(id).get("document_id")).longValue();
        Map<String, Object> d = docs.get(docId);
        byte[] bytes;
        try { bytes = docs.bytes(docId); }
        catch (java.nio.file.NoSuchFileException e) { throw ApiException.notFound("document file for pack item " + id); }
        return ResponseEntity.ok().contentType(MediaType.parseMediaType((String) d.get("mime")))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename((String) d.get("filename"), StandardCharsets.UTF_8).build().toString())
                .body(bytes);
    }
}
