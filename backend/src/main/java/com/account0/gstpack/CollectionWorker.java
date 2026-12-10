package com.account0.gstpack;

import com.account0.common.Tenant;
import com.account0.documents.DocumentService;
import com.account0.extraction.ExtractionService;
import com.account0.zer0.TokenExchangeClient;
import com.account0.zer0.Zer0Exception;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The collection workflow of agent.md › Collection orchestration (P14) — code, not an agent loop:
 * exchange the delegation for an inbox0 identity → find_invoices (all pages) → keep only document parts not collected
 * before (keyed on mailbox + message + part, so a re-run fetches nothing) → at most ACCOUNT0_COLLECT_MAX_DOCS parts with
 * ACCOUNT0_COLLECT_CONCURRENCY workers: get_invoice_document → store (SHA-256 duplicate = a source on the existing row)
 * → PROCESSING row + GMAIL source → one extraction → PackIngestService.afterExtraction (same as a manual upload).
 * Finalize always runs.
 *
 * <p>Counter semantics (gst_collection_run; exact, the P14 gate asserts them):
 * <ul>
 * <li>{@code mailboxes_total}: mailbox entries reported by find_invoices; {@code mailboxes_searched}: those with searched=true.</li>
 * <li>{@code emails_found}: distinct (mailbox, message_id) candidates over all pages.</li>
 * <li>{@code docs_skipped_known}: document parts NOT fetched because a GMAIL source with the same mailbox + message +
 *     part already exists (earlier run) — plus re-asked body renderings that were not upgraded.</li>
 * <li>{@code docs_upgraded}: re-asked body renderings (fetch_source body_render) whose row switched to the vendor's own
 *     document (hosted_link / attachment, new bytes); not part of docs_fetched or the outcome counters below.</li>
 * <li>{@code not_fetched_limit}: new parts beyond ACCOUNT0_COLLECT_MAX_DOCS (a re-run continues with them).</li>
 * <li>{@code docs_fetched}: get_invoice_document calls that returned a document.</li>
 * <li>Every fetched document then lands in exactly one of: {@code invoices_extracted} (after its extraction the document
 *     is the document of an INCLUDED pack row — In, Out or needs-direction), {@code skipped_non_invoice} (its row became
 *     SKIPPED), {@code duplicates} (its bytes equal a document already in the pack — SHA-256, no extraction — or its
 *     extraction produced the dedupe key of an existing row, so it was merged into that row as a source) or
 *     {@code failed} (unsupported type / checksum mismatch / extraction FAILED).</li>
 * <li>{@code failed} also counts parts whose get_invoice_document was refused or errored (not fetched).</li>
 * </ul>
 * So docs_fetched = invoices_extracted + skipped_non_invoice + duplicates + (failed − fetch errors).
 */
@Component
public class CollectionWorker {
    private static final Logger log = LoggerFactory.getLogger(CollectionWorker.class);
    /** inbox0 keeps at most 500 candidates per find; 20 pages of 50 cover them. */
    static final int DAYS_BEFORE = 5, DAYS_AFTER = 15, MAX_PAGES = 20;
    static final Duration IDENTITY_MARGIN = Duration.ofSeconds(30);
    static final String EXPIRED = "Authorization expired — click Collect month again";

    private final CollectionRuns runs;
    private final PackRepository repo;
    private final DocumentService docs;
    private final ExtractionService extraction;
    private final PackIngestService ingest;
    private final TokenExchangeClient exchange;
    private final ObjectMapper om;
    private final int maxDocs, concurrency;
    private final String timezone;

    private final ExecutorService runExec = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "collect-run"); t.setDaemon(true); return t; });
    private final Map<Long, CountDownLatch> authDone = new ConcurrentHashMap<>();
    private final Set<Long> active = ConcurrentHashMap.newKeySet();
    /** DB writes of the store step are serialised (SHA-256 check + insert must not interleave). */
    private final Object storeLock = new Object();

    public CollectionWorker(CollectionRuns runs, PackRepository repo, DocumentService docs, ExtractionService extraction, PackIngestService ingest, TokenExchangeClient exchange,
                            ObjectMapper om, @Value("${account0.collect.max-docs:150}") int maxDocs,
                            @Value("${account0.collect.concurrency:3}") int concurrency, @Value("${account0.timezone:Asia/Kolkata}") String timezone) {
        this.runs = runs; this.repo = repo; this.docs = docs; this.extraction = extraction; this.ingest = ingest; this.exchange = exchange; this.om = om;
        this.maxDocs = Math.max(1, maxDocs); this.concurrency = Math.max(1, Math.min(10, concurrency)); this.timezone = timezone;
    }

    public boolean isActive(long runId) { return active.contains(runId); }

    public void awaitAuth(long runId, Duration max) throws InterruptedException {
        CountDownLatch l = authDone.get(runId);
        if (l != null) l.await(max.toMillis(), TimeUnit.MILLISECONDS);
    }

    public void submit(long runId, long tenantId, String period, TokenExchangeClient.Issued delegation, String url, String bearer) {
        authDone.put(runId, new CountDownLatch(1));
        active.add(runId);
        runExec.submit(() -> Tenant.runAs(tenantId, () -> {
            try { new Run(runId, tenantId, period, delegation, url, bearer).execute(); }
            finally { active.remove(runId); CountDownLatch l = authDone.remove(runId); if (l != null) l.countDown(); }
        }));
    }

    /** Cached inbox0 identity: re-exchanged from the delegation 30 s before it expires; never past the delegation. */
    final class IdentityCache {
        private final TokenExchangeClient.Issued delegation;
        private TokenExchangeClient.Issued current;
        IdentityCache(TokenExchangeClient.Issued delegation) { this.delegation = delegation; }
        synchronized String get() {
            Instant now = Instant.now();
            if (current != null && now.isBefore(current.expiresAt().minus(IDENTITY_MARGIN))) return current.token();
            if (!now.isBefore(delegation.expiresAt())) throw new DelegationExpired();
            current = exchange.inbox0Identity(delegation.token());
            return current.token();
        }
    }

    static final class DelegationExpired extends RuntimeException { DelegationExpired() { super(EXPIRED); } }

    /** One run's state. */
    final class Run {
        final long id, tenantId;
        final String period;
        final TokenExchangeClient.Issued delegation;
        final String url, bearer;
        final AtomicInteger in = new AtomicInteger(), out = new AtomicInteger(), needsDirection = new AtomicInteger();
        final List<String> notes = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<String> abort = new AtomicReference<>();
        long batchId;

        Run(long id, long tenantId, String period, TokenExchangeClient.Issued delegation, String url, String bearer) {
            this.id = id; this.tenantId = tenantId; this.period = period; this.delegation = delegation; this.url = url; this.bearer = bearer;
        }

        void execute() {
            String status = "DONE", reason = null;
            try {
                IdentityCache tok = new IdentityCache(delegation);
                // a refusal here (agent link off, no role on inbox0, scope) ends the run FAILED before anything is fetched;
                // the auth latch is then released only after finish(), so an MCP caller sees the final status
                try { tok.get(); }
                catch (Zer0Exception e) { status = "FAILED"; reason = e.reason(); return; }
                catch (DelegationExpired e) { status = "FAILED"; reason = EXPIRED; return; }
                CountDownLatch auth = authDone.get(id);
                if (auth != null) auth.countDown();

                Inbox0McpClient inbox0 = new Inbox0McpClient(url, bearer, tok::get, om);
                List<PackRepository.GmailPart> parts;
                try { parts = find(inbox0); }
                catch (Inbox0McpClient.ToolError e) { status = "FAILED"; reason = "inbox0: " + e.getMessage(); return; }
                catch (Inbox0McpClient.Unavailable e) { status = "FAILED"; reason = e.getMessage(); return; }

                List<PackRepository.GmailPart> todo = new ArrayList<>();
                List<Recheck> recheck = new ArrayList<>();
                int known = 0;
                for (PackRepository.GmailPart p : parts) {
                    Map<String, Object> src = repo.gmailSource(p.mailbox(), p.messageId(), p.attachmentId());
                    if (src == null) todo.add(p);
                    else if ("body".equals(p.attachmentId()) && PackRepository.upgradable(src)) recheck.add(new Recheck(p, src));
                    else known++;
                }
                if (todo.size() > maxDocs) {
                    runs.set(id, "not_fetched_limit", todo.size() - maxDocs);
                    todo = new ArrayList<>(todo.subList(0, maxDocs));
                }
                // body renderings are re-asked after the new parts, within the same document budget (C17 upgrade)
                int budget = Math.max(0, maxDocs - todo.size());
                if (recheck.size() > budget) {
                    known += recheck.size() - budget;
                    recheck = new ArrayList<>(recheck.subList(0, budget));
                }
                runs.set(id, "docs_skipped_known", known);
                if (!todo.isEmpty() || !recheck.isEmpty()) {
                    batchId = docs.newBatch("GST_PACK");
                    ExecutorService pool = Executors.newFixedThreadPool(concurrency, r -> { Thread t = new Thread(r, "collect-doc-" + id); t.setDaemon(true); return t; });
                    try {
                        List<Future<?>> fs = new ArrayList<>();
                        for (PackRepository.GmailPart p : todo) fs.add(pool.submit(() -> Tenant.runAs(tenantId, () -> part(inbox0, p))));
                        for (Recheck rc : recheck) fs.add(pool.submit(() -> Tenant.runAs(tenantId, () -> recheck(inbox0, rc))));
                        for (Future<?> f : fs) {
                            try { f.get(); } catch (ExecutionException e) { log.warn("gstpack.collect run={} part error={}", id, String.valueOf(e.getCause())); }
                        }
                    } finally { pool.shutdownNow(); }
                }
                if (abort.get() != null) { status = "INTERRUPTED"; reason = abort.get(); }
            } catch (Exception e) {
                log.error("gstpack.collect run={} crashed", id, e);
                status = "FAILED"; reason = "Collection stopped: " + e.getMessage();
            } finally {
                finish(status, reason);
            }
        }

        /** find_invoices over all pages → document parts (attachments, or the body for body candidates); updates mailbox/email counters. */
        List<PackRepository.GmailPart> find(Inbox0McpClient inbox0) {
            Map<String, JsonNode> mailboxes = new LinkedHashMap<>();
            Map<String, JsonNode> candidates = new LinkedHashMap<>();
            String page = null;
            String inboxMessage = null;
            // the month widened by DAYS_BEFORE / DAYS_AFTER, as from/to dates (to exclusive)
            java.time.YearMonth ym = java.time.YearMonth.parse(period);
            java.time.LocalDate windowFrom = ym.atDay(1).minusDays(DAYS_BEFORE), windowTo = ym.plusMonths(1).atDay(1).plusDays(DAYS_AFTER);
            for (int i = 0; i < MAX_PAGES; i++) {
                JsonNode r = inbox0.findInvoices(windowFrom, windowTo, timezone, page);
                for (JsonNode m : r.path("mailboxes")) mailboxes.putIfAbsent(m.path("address").asText(), m);
                for (JsonNode c : r.path("candidates")) candidates.putIfAbsent(c.path("mailbox").asText() + "\u0000" + c.path("message_id").asText(), c);
                if (inboxMessage == null && r.hasNonNull("message")) inboxMessage = r.get("message").asText();
                page = r.hasNonNull("next_page_token") && !r.get("next_page_token").asText().isBlank() ? r.get("next_page_token").asText() : null;
                if (page == null) break;
            }
            int searched = 0;
            for (JsonNode m : mailboxes.values()) {
                if (m.path("searched").asBoolean(false)) searched++;
                String err = m.hasNonNull("error") ? m.get("error").asText() : null;
                if (err != null && !err.isBlank()) notes.add(m.path("address").asText() + ": " + mailboxError(err));
            }
            if (mailboxes.isEmpty()) notes.add(inboxMessage != null ? "inbox0: " + inboxMessage : "No mailboxes connected in inbox0 — connect your Gmail there first");
            runs.set(id, "mailboxes_total", mailboxes.size());
            runs.set(id, "mailboxes_searched", searched);
            runs.set(id, "emails_found", candidates.size());
            runs.message(id, "Found " + plural(candidates.size(), "email") + " in " + plural(searched, "mailbox") + "; fetching documents…");
            List<PackRepository.GmailPart> parts = new ArrayList<>();
            for (JsonNode c : candidates.values()) {
                String mailbox = c.path("mailbox").asText(), msg = c.path("message_id").asText();
                String thread = text(c, "thread_id"), link = text(c, "email_link"), date = text(c, "date"), subject = text(c, "subject"), from = text(c, "from"), hint = text(c, "direction_hint");
                for (JsonNode a : c.path("attachments")) {
                    String aid = text(a, "attachment_id");
                    if (aid == null) continue;
                    parts.add(new PackRepository.GmailPart(mailbox, msg, thread, aid, text(a, "filename"), link, date, subject, from, hint));
                }
                if (c.path("body_candidate").asBoolean(false))
                    parts.add(new PackRepository.GmailPart(mailbox, msg, thread, "body", null, link, date, subject, from, hint));
            }
            return parts;
        }

        /** get_invoice_document; null when the run must stop (abort set) — tool errors are thrown to the caller. */
        JsonNode fetch(Inbox0McpClient inbox0, PackRepository.GmailPart p) {
            try {
                return inbox0.getInvoiceDocument(p.mailbox(), p.messageId(), "body".equals(p.attachmentId()) ? null : p.attachmentId());
            } catch (Zer0Exception.ExchangeRefused e) {
                abort.compareAndSet(null, e.grantProblem() ? EXPIRED : e.reason());
            } catch (DelegationExpired e) {
                abort.compareAndSet(null, EXPIRED);
            } catch (Zer0Exception e) {
                abort.compareAndSet(null, e.reason());
            }
            return null;
        }

        /**
         * Re-asks a body rendering (architecture.md › Upgrade of body renderings): a vendor document with new bytes replaces
         * the row's document (one extraction, user choices kept) and counts docs_upgraded; anything else counts as known.
         */
        void recheck(Inbox0McpClient inbox0, Recheck rc) {
            if (abort.get() != null) return;
            PackRepository.GmailPart p = rc.part();
            long sourceId = ((Number) rc.source().get("id")).longValue();
            JsonNode doc;
            try { doc = fetch(inbox0, p); }
            catch (Inbox0McpClient.ToolError | Inbox0McpClient.Unavailable e) {
                runs.increment(id, "docs_skipped_known", 1);
                note(p.mailbox() + ": could not re-check an email-body receipt (" + e.getMessage() + ")");
                return;
            }
            if (doc == null) return;
            String fs = Inbox0McpClient.fetchSource(doc), host = Inbox0McpClient.linkHost(doc);
            if ("body_render".equals(fs)) { runs.increment(id, "docs_skipped_known", 1); return; }
            byte[] bytes = decode(doc);
            String sha = DocumentService.sha256(bytes), declaredSha = text(doc, "sha256");
            String filename = Optional.ofNullable(text(doc, "filename")).orElse("invoice-" + p.messageId() + ".pdf");
            String mime = DocumentService.mimeFor(filename, text(doc, "mime"));
            if (bytes.length == 0 || (declaredSha != null && !declaredSha.equalsIgnoreCase(sha)) || !PackIngestService.TYPES.contains(mime)
                    || bytes.length > PackIngestService.MAX_BYTES) {
                runs.increment(id, "docs_skipped_known", 1);
                note(filename + ": vendor PDF not usable (damaged, unsupported type or too large); kept the email-body version");
                return;
            }
            long newDoc;
            PackIngestService.UpgradeSnapshot snap;
            synchronized (storeLock) {
                Map<String, Object> src = repo.gmailSource(p.mailbox(), p.messageId(), p.attachmentId());
                long curDoc = src == null || src.get("document_id") == null ? -1 : ((Number) src.get("document_id")).longValue();
                if (src != null && sha.equalsIgnoreCase(String.valueOf(src.get("document_sha")))) {
                    // same bytes: only correct where they came from, so it is not re-asked again
                    repo.updateSourceFetch(sourceId, fs, host, curDoc);
                    runs.increment(id, "docs_skipped_known", 1);
                    return;
                }
                if (!PackRepository.upgradable(src) || repo.itemIdBySha(sha) != null) { runs.increment(id, "docs_skipped_known", 1); return; }
                newDoc = docs.storeUnqueued(bytes, filename, mime, "GST_PACK_GMAIL", batchId, null);
                snap = ingest.beginUpgrade(((Number) src.get("item_id")).longValue(), newDoc);
            }
            try { extraction.extract(newDoc); }
            catch (Exception e) { log.warn("gstpack.collect run={} doc={} upgrade extraction error={}", id, newDoc, e.getMessage()); extraction.markFailed(newDoc, e.getMessage()); }
            PackIngestService.UpgradeResult r;
            synchronized (storeLock) { r = ingest.finishUpgrade(snap, newDoc, sourceId, fs, host); }
            if (r.upgraded()) {
                runs.increment(id, "docs_upgraded", 1);
                for (String n : r.notes()) note(filename + ": " + n);
                log.info("gstpack.collect run={} item={} upgrade doc {} -> {} source={} host={}", id, snap.itemId(), snap.oldDocumentId(), newDoc, fs, host);
            } else {
                runs.increment(id, "docs_skipped_known", 1);
                note(filename + ": " + r.reason());
            }
        }

        /** Fetch → store → extract one part; counts exactly one outcome. */
        void part(Inbox0McpClient inbox0, PackRepository.GmailPart p) {
            if (abort.get() != null) return;
            JsonNode doc;
            try { doc = fetch(inbox0, p); }
            catch (Inbox0McpClient.ToolError | Inbox0McpClient.Unavailable e) {
                runs.increment(id, "failed", 1);
                note(p.mailbox() + ": " + e.getMessage());
                return;
            }
            if (doc == null) return;
            runs.increment(id, "docs_fetched", 1);
            String fetchSource = Inbox0McpClient.fetchSource(doc), linkHost = Inbox0McpClient.linkHost(doc);
            byte[] bytes = decode(doc);
            String sha = DocumentService.sha256(bytes);
            String declaredSha = text(doc, "sha256");
            String filename = Optional.ofNullable(text(doc, "filename")).orElse(Optional.ofNullable(p.filename()).orElse("email-" + p.messageId() + ".pdf"));
            String mime = DocumentService.mimeFor(filename, text(doc, "mime"));
            if (bytes.length == 0 || (declaredSha != null && !declaredSha.equalsIgnoreCase(sha))) {
                runs.increment(id, "failed", 1); note(filename + ": document arrived damaged (checksum mismatch)"); return;
            }
            if (!PackIngestService.TYPES.contains(mime)) {
                runs.increment(id, "failed", 1); note(filename + ": unsupported type " + mime); return;
            }
            if (bytes.length > PackIngestService.MAX_BYTES) {
                runs.increment(id, "failed", 1); note(filename + ": larger than 25 MB"); return;
            }
            long docId;
            synchronized (storeLock) {
                Long existing = repo.itemIdBySha(sha);
                if (existing != null) {
                    Map<String, Object> it = repo.item(existing);
                    long dup = docs.storeUnqueued(bytes, filename, mime, "GST_PACK_GMAIL", batchId, ((Number) it.get("document_id")).longValue());
                    repo.insertGmailSource(existing, p, dup, id, fetchSource, linkHost);
                    runs.increment(id, "duplicates", 1);
                    return;
                }
                docId = docs.storeUnqueued(bytes, filename, mime, "GST_PACK_GMAIL", batchId, null);
                long itemId = repo.insertItem(period, docId);
                repo.insertGmailSource(itemId, p, docId, id, fetchSource, linkHost);
            }
            try { extraction.extract(docId); }
            catch (Exception e) { log.warn("gstpack.collect run={} doc={} extraction error={}", id, docId, e.getMessage()); extraction.markFailed(docId, e.getMessage()); }
            Map<String, Object> item = repo.itemByDocument(docId);
            if (item == null) { runs.increment(id, "duplicates", 1); return; }   // merged into an existing row (same dedupe key)
            switch (String.valueOf(item.get("status"))) {
                case "INCLUDED", "EXCLUDED" -> {
                    runs.increment(id, "invoices_extracted", 1);
                    Object d = item.get("direction");
                    if ("IN".equals(d)) in.incrementAndGet(); else if ("OUT".equals(d)) out.incrementAndGet(); else needsDirection.incrementAndGet();
                }
                case "SKIPPED" -> runs.increment(id, "skipped_non_invoice", 1);
                default -> runs.increment(id, "failed", 1);
            }
        }

        void note(String n) { if (notes.size() < 20) notes.add(n); }

        void finish(String status, String reason) {
            Map<String, Object> r = runs.row(id);
            String msg;
            if ("FAILED".equals(status) && n(r, "docs_fetched") == 0 && reason != null) msg = reason;
            else {
                msg = summary(r);
                if (reason != null) msg = reason + ". " + msg;
            }
            runs.finish(id, status, msg);
            log.info("gstpack.collect run={} tenant={} period={} status={} fetched={} extracted={} skipped={} duplicates={} failed={}",
                    id, tenantId, period, status, n(r, "docs_fetched"), n(r, "invoices_extracted"), n(r, "skipped_non_invoice"), n(r, "duplicates"), n(r, "failed"));
        }

        /** "Found 41 emails in 2 mailboxes; 23 invoices (14 In, 9 Out), 3 skipped, 2 duplicates" + extras. */
        String summary(Map<String, Object> r) {
            StringBuilder b = new StringBuilder("Found ").append(plural(n(r, "emails_found"), "email")).append(" in ").append(plural(n(r, "mailboxes_searched"), "mailbox"))
                    .append("; ").append(plural(n(r, "invoices_extracted"), "invoice"))
                    .append(" (").append(in.get()).append(" In, ").append(out.get()).append(" Out");
            if (needsDirection.get() > 0) b.append(", ").append(needsDirection.get()).append(" need direction");
            b.append("), ").append(n(r, "skipped_non_invoice")).append(" skipped, ").append(plural(n(r, "duplicates"), "duplicate"));
            if (n(r, "failed") > 0) b.append(", ").append(n(r, "failed")).append(" failed");
            if (n(r, "docs_upgraded") > 0) b.append("; ").append(n(r, "docs_upgraded")).append(" upgraded to vendor PDF");
            if (n(r, "docs_skipped_known") > 0) b.append("; ").append(n(r, "docs_skipped_known")).append(" already collected");
            if (n(r, "not_fetched_limit") > 0) b.append("; ").append(n(r, "not_fetched_limit")).append(" not fetched (limit ").append(maxDocs).append(") — run again to continue");
            synchronized (notes) { for (String x : new LinkedHashSet<>(notes)) b.append("; ").append(x); }
            return b.toString();
        }
    }

    static String mailboxError(String err) {
        return switch (err) {
            case "needs_reconnect" -> "needs reconnecting in inbox0 (not searched)";
            case "rate_limited" -> "Gmail rate limit — try again later";
            default -> err;
        };
    }

    static String plural(long n, String word) {
        String w = n == 1 ? word : (word.endsWith("x") ? word + "es" : word + "s");
        return n + " " + w;
    }

    record Recheck(PackRepository.GmailPart part, Map<String, Object> source) {}

    static byte[] decode(JsonNode doc) {
        try { return Base64.getDecoder().decode(doc.path("data_base64").asText("")); }
        catch (IllegalArgumentException e) { return new byte[0]; }
    }

    static long n(Map<String, Object> r, String col) { return r != null && r.get(col) instanceof Number x ? x.longValue() : 0; }
    static String text(JsonNode j, String f) { JsonNode v = j.get(f); return v == null || v.isNull() || v.asText().isEmpty() ? null : v.asText(); }
}
