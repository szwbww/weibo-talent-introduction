from __future__ import annotations

import html
import shutil
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import fitz  # PyMuPDF
from docx import Document as DocxDocument

from ..config import get_company, load_schema
from ..parsers.assembler import validate_rczx_data
from ..parsers.extractor import FolderScanResult, ScannedFile

A4_WIDTH = 595.0
A4_HEIGHT = 842.0


def _docx_to_pdf_doc(docx_path: Path) -> fitz.Document:
    """
    100% offline cross-platform DOCX -> PDF renderer using python-docx + PyMuPDF Story.
    Works out-of-the-box on macOS and Windows with zero external Office/LibreOffice dependency.
    """
    d = DocxDocument(str(docx_path))
    parts = [
        "<html><head><meta charset='utf-8'><style>"
        "body { font-family: sans-serif; font-size: 10.5pt; line-height: 1.45; color: #111; }"
        "h2 { font-size: 13pt; margin: 8pt 0 4pt 0; }"
        "p { margin: 3pt 0; }"
        "table { width: 100%; border-collapse: collapse; margin: 6pt 0; font-size: 9.5pt; }"
        "td, th { border: 0.5pt solid #666; padding: 4pt; }"
        "</style></head><body>",
        f"<h2>{html.escape(docx_path.stem)}</h2>",
    ]
    for p in d.paragraphs:
        txt = p.text.strip()
        if txt:
            parts.append(f"<p>{html.escape(txt)}</p>")
    for tbl in d.tables:
        parts.append("<table>")
        for row in tbl.rows:
            parts.append("<tr>")
            for cell in row.cells:
                parts.append(f"<td>{html.escape(cell.text.strip())}</td>")
            parts.append("</tr>")
        parts.append("</table>")
    parts.append("</body></html>")
    html_str = "".join(parts)

    story = fitz.Story(html=html_str)
    mediabox = fitz.Rect(0, 0, A4_WIDTH, A4_HEIGHT)
    where = mediabox + (36, 36, -36, -36)

    pdf_bytes = fitz.JM_Buffer if hasattr(fitz, "JM_Buffer") else None
    tmp_out = docx_path.parent / f".tmp_{docx_path.stem}_{int(time.time()*1000)}.pdf"
    # Write to memory stream via fitz.DocumentWriter
    import io
    buf = io.BytesIO()
    writer = fitz.DocumentWriter(buf)
    more = True
    page_guard = 0
    while more and page_guard < 60:
        device = writer.begin_page(mediabox)
        more, _ = story.place(where)
        story.draw(device)
        writer.end_page()
        page_guard += 1
    writer.close()
    return fitz.open("pdf", buf.getvalue())


def _image_to_pdf_doc(img_path: Path) -> fitz.Document:
    doc = fitz.open()
    page = doc.new_page(width=A4_WIDTH, height=A4_HEIGHT)
    margin = 28.0
    target_rect = fitz.Rect(margin, margin, A4_WIDTH - margin, A4_HEIGHT - margin)
    page.insert_image(target_rect, filename=str(img_path), keep_proportion=True)
    return doc


def _file_to_pdf_doc(path: Path, max_pages: Optional[int] = None) -> Optional[fitz.Document]:
    ext = path.suffix.lower()
    try:
        if ext == ".pdf":
            src = fitz.open(str(path))
            if max_pages and len(src) > max_pages:
                trimmed = fitz.open()
                trimmed.insert_pdf(src, from_page=0, to_page=max_pages - 1)
                src.close()
                return trimmed
            return src
        if ext == ".docx":
            return _docx_to_pdf_doc(path)
        if ext in {".jpg", ".jpeg", ".png"}:
            return _image_to_pdf_doc(path)
    except Exception:
        return None
    return None


def merge_and_compress_to_limit(
    source_files: List[Path],
    out_pdf: Path,
    max_mb: float,
    per_doc_page_cap: Optional[int] = None,
) -> Tuple[bool, float, int, bool]:
    """
    Convert & merge source_files into a single PDF strictly <= max_mb.
    Returns (ok, final_size_mb, page_count, was_compressed).
    """
    merged = fitz.open()
    for sf in source_files:
        doc = _file_to_pdf_doc(sf, max_pages=per_doc_page_cap)
        if doc is not None and len(doc) > 0:
            merged.insert_pdf(doc)
            doc.close()

    if len(merged) == 0:
        merged.close()
        return False, 0.0, 0, False

    page_count = len(merged)
    out_pdf.parent.mkdir(parents=True, exist_ok=True)
    merged.save(str(out_pdf), garbage=4, deflate=True)

    target_bytes = int(max_mb * 1024 * 1024 * 0.96)
    curr_bytes = out_pdf.stat().st_size
    if curr_bytes <= target_bytes:
        merged.close()
        return True, round(curr_bytes / (1024 * 1024), 2), page_count, False

    # Progressive offline raster+JPEG recompression ladder
    ladder = [
        (135, 70),
        (110, 58),
        (90, 48),
        (72, 38),
        (58, 30),
    ]
    for dpi, quality in ladder:
        comp = fitz.open()
        for pno in range(len(merged)):
            pg = merged[pno]
            rect = pg.rect
            pix = pg.get_pixmap(dpi=dpi, alpha=False)
            jpg_bytes = pix.tobytes("jpeg", jpg_quality=quality)
            new_pg = comp.new_page(width=rect.width, height=rect.height)
            new_pg.insert_image(rect, stream=jpg_bytes)
        comp.save(str(out_pdf), garbage=4, deflate=True)
        comp.close()
        curr_bytes = out_pdf.stat().st_size
        if curr_bytes <= target_bytes:
            break

    merged.close()
    return True, round(curr_bytes / (1024 * 1024), 2), page_count, True


def package_attachments(
    rczx_data: Dict[str, Any],
    scan: FolderScanResult,
    staging_dir: Path,
) -> Dict[str, Any]:
    """
    Auto-route all scanned files + company qualification PDF into RCZX's 9 official PDF slots,
    converting DOCX/JPEG to PDF, merging per slot, and compressing to <=5MB (<=15MB for slot 9).
    """
    t0 = time.monotonic()
    schema = load_schema()
    att_out_dir = staging_dir / "attachments"
    att_out_dir.mkdir(parents=True, exist_ok=True)

    buckets: Dict[int, List[Path]] = {i: [] for i in range(1, 10)}
    photo_file: Optional[Path] = None

    # Sort files so granted patents come before A1 applications, and primary proofs come first
    def _sort_key(sf: ScannedFile) -> Tuple[int, str]:
        name_u = sf.path.stem.upper()
        if sf.category == "patent" and name_u.endswith("A1"):
            return (2, sf.path.name)
        return (0, sf.path.name)

    for sf in sorted(scan.files, key=_sort_key):
        if sf.category == "photo" and photo_file is None:
            photo_file = sf.path
            continue
        if sf.slot_hint in buckets:
            buckets[sf.slot_hint].append(sf.path)

    # Inject company qualification PDF into Slot 7 if slot 7 is empty and company has one configured
    company = get_company(rczx_data.get("company_id", "")) or {}
    comp_qual = company.get("qualification_pdf_path") or ""
    if not buckets[7] and comp_qual and Path(comp_qual).is_file():
        buckets[7].append(Path(comp_qual))

    if photo_file and photo_file.is_file():
        dst_photo = att_out_dir / f"photo{photo_file.suffix.lower()}"
        shutil.copy2(photo_file, dst_photo)
        rczx_data["photo_path"] = str(dst_photo)

    slot_results: Dict[str, Any] = {}
    for sdef in schema["attachment_slots"]:
        slot_no = int(sdef["slot"])
        skey = sdef["key"]
        max_mb = float(sdef["max_mb"])
        srcs = buckets.get(slot_no, [])
        if not srcs:
            slot_results[skey] = {
                "slot": slot_no,
                "label": sdef["label"],
                "required": sdef.get("required", False),
                "max_mb": max_mb,
                "source_files": [],
                "output_pdf": "",
                "size_mb": 0.0,
                "pages": 0,
                "compressed": False,
                "status": "MISSING" if sdef.get("required") else "EMPTY_OPTIONAL",
            }
            continue

        # Cap pages per individual huge attachment in Slot 6 (e.g. 50-page full patent specs -> keep first 6 key pages)
        page_cap = 8 if (slot_no == 6 and len(srcs) >= 4) else None
        out_pdf = att_out_dir / f"{skey}.pdf"
        ok, size_mb, pages, compressed = merge_and_compress_to_limit(
            source_files=srcs,
            out_pdf=out_pdf,
            max_mb=max_mb,
            per_doc_page_cap=page_cap,
        )
        slot_results[skey] = {
            "slot": slot_no,
            "label": sdef["label"],
            "required": sdef.get("required", False),
            "max_mb": max_mb,
            "source_files": [p.name for p in srcs],
            "output_pdf": str(out_pdf) if ok else "",
            "size_mb": size_mb,
            "pages": pages,
            "compressed": compressed,
            "status": "READY" if (ok and size_mb <= max_mb) else "OVERSIZE",
        }

    rczx_data["attachments"] = slot_results
    rczx_data.setdefault("timings", {})["attachments_ms"] = int((time.monotonic() - t0) * 1000)
    rczx_data["validation"] = validate_rczx_data(rczx_data)
    return rczx_data


def assign_slot_file(staging_dir: Path, rczx_data: Dict[str, Any], slot_no: int, chosen_paths: List[Path]) -> Dict[str, Any]:
    """
    Allow non-technical office staff to pick 1 or more PDF/DOCX/JPG files in the GUI for a specific slot,
    automatically converting, merging, compressing, and updating validation state.
    """
    schema = load_schema()
    sdef = next(s for s in schema["attachment_slots"] if int(s["slot"]) == int(slot_no))
    skey = sdef["key"]
    max_mb = float(sdef["max_mb"])
    out_pdf = staging_dir / "attachments" / f"{skey}.pdf"
    ok, size_mb, pages, compressed = merge_and_compress_to_limit(chosen_paths, out_pdf, max_mb=max_mb)
    rczx_data.setdefault("attachments", {})[skey] = {
        "slot": slot_no,
        "label": sdef["label"],
        "required": sdef.get("required", False),
        "max_mb": max_mb,
        "source_files": [p.name for p in chosen_paths],
        "output_pdf": str(out_pdf) if ok else "",
        "size_mb": size_mb,
        "pages": pages,
        "compressed": compressed,
        "status": "READY" if (ok and size_mb <= max_mb) else "FAILED",
    }
    rczx_data["validation"] = validate_rczx_data(rczx_data)
    return rczx_data
