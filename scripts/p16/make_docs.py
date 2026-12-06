"""P16 gate helper: writes one small, valid, distinct PDF per seeded document into the gate document folder and prints
the SQL that stores each file's real sha256 and size on its document row.

Usage: gate_psql -c "SELECT d.id, d.stored_path, d.filename, COALESCE(i.counterparty_name,''), COALESCE(i.invoice_no,''),
                            COALESCE(i.invoice_date,'') FROM document d LEFT JOIN invoice i ON i.document_id=d.id ..." \
         | python3 make_docs.py <documentsDir> > updates.sql
Input: psql -tA rows "id|stored_path|filename|party|invoiceNo|invoiceDate". Python 3 standard library only.
"""
import hashlib, os, sys


def pdf(lines):
    """A one-page PDF (Helvetica text) with a correct xref table."""
    def esc(s):
        return s.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)").encode("latin-1", "replace").decode("latin-1")
    stream = "BT /F1 14 Tf 72 760 Td 18 TL " + " ".join(f"({esc(l)}) '" for l in lines) + " ET"
    objs = [
        "<< /Type /Catalog /Pages 2 0 R >>",
        "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>",
        f"<< /Length {len(stream.encode('latin-1'))} >>\nstream\n{stream}\nendstream",
        "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ]
    out = b"%PDF-1.4\n"
    offsets = []
    for i, o in enumerate(objs, 1):
        offsets.append(len(out))
        out += f"{i} 0 obj\n{o}\nendobj\n".encode("latin-1")
    xref = len(out)
    out += f"xref\n0 {len(objs) + 1}\n0000000000 65535 f \n".encode()
    for off in offsets:
        out += f"{off:010d} 00000 n \n".encode()
    out += f"trailer\n<< /Size {len(objs) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode()
    return out


def main():
    if len(sys.argv) != 2:
        sys.exit("usage: python3 make_docs.py <documentsDir>  (rows on stdin)")
    target = sys.argv[1]
    os.makedirs(target, exist_ok=True)
    n = 0
    for raw in sys.stdin:
        raw = raw.rstrip("\n")
        if not raw:
            continue
        doc_id, key, filename, party, inv_no, inv_date = (raw.split("|") + [""] * 6)[:6]
        if "/" in key or "\\" in key or key in (".", "..") or not key:
            sys.exit(f"bad stored_path for document {doc_id}: {key!r}")
        body = pdf(["TAX INVOICE (P16 gate fixture - fictional)", f"Document #{doc_id}: {filename}",
                    f"Party: {party}", f"Invoice no: {inv_no}", f"Invoice date: {inv_date}"])
        with open(os.path.join(target, key), "wb") as f:
            f.write(body)
        sha = hashlib.sha256(body).hexdigest()
        print(f"UPDATE document SET sha256='{sha}', size_bytes={len(body)} WHERE tenant_id=1 AND id={int(doc_id)};")
        n += 1
    if n == 0:
        sys.exit("no document rows on stdin")
    print(f"-- {n} document files written to {target}", file=sys.stderr)


if __name__ == "__main__":
    main()
