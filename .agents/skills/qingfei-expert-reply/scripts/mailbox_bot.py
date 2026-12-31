#!/usr/bin/env python3
"""Read-only thread fetcher, inbound attachment downloader & optimistic-locked mailbox draft saver for Qingfei Expert Reply Bot.

Safety boundaries:
- Never calls any send/dispatch endpoint.
- Inbound attachment listing/downloading uses read-only GET endpoints; when an attachment is
  METADATA_ONLY / MATERIAL_NOT_READY, it may trigger the whitelisted non-sending material transfer
  endpoint (POST /api/expert-contacts/{contactId}/materials/transfers) and poll read-only status.
- Preserves existing ACTIVE draft attachments, meeting blocks, and pinned recipientEmail.
- Enforces CAS expectedVersion and surfaces 409 conflicts without blind overwrite.
"""

from __future__ import annotations

import argparse
from datetime import datetime, timedelta, timezone
import hashlib
import html
import http.cookiejar
import json
import mimetypes
import os
import pathlib
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from typing import Any, Dict, List, Optional, Tuple


URL_PATTERN = re.compile(r"https?://[^\s<>\"']+")
ALLOWED_ATTACHMENT_SOURCES = ("INBOUND_PROCESSING", "MAIL_RECORD")
DEFAULT_MATERIALIZE_TIMEOUT_SECONDS = 60.0
DEFAULT_MATERIALIZE_POLL_INTERVAL_SECONDS = 1.0
TERMINAL_MATERIAL_ERROR_STATES = ("FAILED", "SOURCE_UNAVAILABLE")
SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parents[3]


class MaterialNotReadyError(RuntimeError):
    """Raised when downloading an inbound attachment returns HTTP 409 MATERIAL_NOT_READY."""

    def __init__(self, attachment_id: int, state: Optional[str], detail_message: str):
        self.attachment_id = int(attachment_id)
        self.state = str(state) if state is not None else None
        self.detail_message = str(detail_message or "")
        super().__init__(
            f"附件 {self.attachment_id} 尚未就绪 (MATERIAL_NOT_READY, "
            f"state={self.state}): {self.detail_message}"
        )


def load_env_file(env_path: Optional[pathlib.Path] = None) -> Dict[str, str]:
    candidates = (
        [env_path]
        if env_path is not None
        else [
            SCRIPT_DIR / ".env.mailbot",
            REPO_ROOT / ".env.mailbot",
        ]
    )
    loaded: Dict[str, str] = {}
    for candidate in candidates:
        if candidate and candidate.is_file():
            for raw_line in candidate.read_text(encoding="utf-8").splitlines():
                line = raw_line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key, value = line.split("=", 1)
                key = key.strip()
                value = value.strip().strip("'").strip('"')
                loaded[key] = value
            break
    for key in ("MAILBOT_BASE_URL", "MAILBOT_USERNAME", "MAILBOT_PASSWORD", "MAILBOT_TIMEOUT"):
        if os.environ.get(key):
            loaded[key] = os.environ[key]
    return loaded


def normalize_manual_text(text: str) -> str:
    """Mirror MailContentService.normalizeManualTextLineBreaks."""
    normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    out: List[str] = []
    pending_blank = False
    for line in normalized.split("\n"):
        if all(ch in (" ", "\t") for ch in line):
            if out:
                pending_blank = True
        else:
            if out:
                out.append("\n\n" if pending_blank else "\n")
            out.append(line)
            pending_blank = False
    return "".join(out)


def plain_text_to_html(plain: str) -> str:
    """Render manual rich-text HTML matching mailbox-chat.js (<div> + <br><br> between paragraphs)
    so blank lines remain visible in both the rich-text editor and recipient email clients,
    while keeping bare URLs clickable as raw URLs."""
    cleaned = normalize_manual_text(plain)
    if not cleaned.strip():
        return ""
    paragraphs = re.split(r"\n\s*\n", cleaned)
    rendered_paragraphs: List[str] = []
    for paragraph in paragraphs:
        escaped = html.escape(paragraph.strip(), quote=True).replace("\n", "<br>")
        urls = sorted(set(URL_PATTERN.findall(paragraph)), key=len, reverse=True)
        for url in urls:
            escaped_url = html.escape(url, quote=True)
            escaped = escaped.replace(escaped_url, f'<a href="{escaped_url}">{escaped_url}</a>')
        rendered_paragraphs.append(escaped)
    return f"<div>{'<br><br>'.join(rendered_paragraphs)}</div>"


def _pick(source: Optional[Dict[str, Any]], keys: List[str]) -> Dict[str, Any]:
    if not isinstance(source, dict):
        return {}
    return {k: source[k] for k in keys if k in source and source[k] is not None}


def sanitize_context(raw_ctx: Optional[Dict[str, Any]], fallback_recipient: Optional[str] = None) -> Dict[str, Any]:
    """Keep only fields accepted by MailReplyDraftContextCodec (FAIL_ON_UNKNOWN_PROPERTIES=true)."""
    ctx = raw_ctx if isinstance(raw_ctx, dict) else {}
    raw_att = ctx.get("outboundAttachmentDraft")
    att_revision = 0
    att_items: List[Dict[str, Any]] = []
    if isinstance(raw_att, dict):
        att_revision = int(raw_att.get("revision") or 0)
        for item in raw_att.get("items") or []:
            if not isinstance(item, dict):
                continue
            state = str(item.get("state") or "failed")
            if state == "uploading":
                state = "failed"
            att_items.append(
                {
                    "key": str(item.get("key") or ""),
                    "state": state,
                    "id": None if item.get("id") is None else str(item["id"]),
                    "filename": str(item.get("filename") or ""),
                    "contentType": str(item.get("contentType") or ""),
                    "byteLength": int(item.get("byteLength") or 0),
                    "sha256": str(item.get("sha256") or ""),
                    "error": (
                        "上传未完成，请重新选择文件"
                        if item.get("state") == "uploading"
                        else item.get("error")
                    ),
                }
            )

    raw_meeting = ctx.get("meeting")
    saved_meeting: Optional[Dict[str, Any]] = None
    if isinstance(raw_meeting, dict):
        saved_meeting = _pick(raw_meeting, ["blockHtml", "blockText", "state", "revision"])
        saved_meeting["input"] = (
            _pick(
                raw_meeting.get("input"),
                ["zoneId", "startLocal", "endLocal", "zoomUrl", "generatedAt"],
            )
            if isinstance(raw_meeting.get("input"), dict)
            else None
        )
        if isinstance(raw_meeting.get("preview"), dict):
            preview_src = raw_meeting["preview"]
            preview = _pick(
                preview_src,
                [
                    "htmlBody",
                    "textBody",
                    "startUtc",
                    "endUtc",
                    "meetingTime",
                    "chinaTime",
                    "durationMinutes",
                ],
            )
            preview["attachment"] = (
                _pick(
                    preview_src.get("attachment"),
                    [
                        "filename",
                        "contentType",
                        "icsText",
                        "byteLength",
                        "sha256",
                        "semanticSha256",
                    ],
                )
                if isinstance(preview_src.get("attachment"), dict)
                else None
            )
            saved_meeting["preview"] = preview
        else:
            saved_meeting["preview"] = None

    anchor = ctx.get("followUpAnchorMailRecordId")
    raw_rec = ctx.get("recommendedSendTime")
    recommended_send_time = None
    if isinstance(raw_rec, dict):
        bj = str(raw_rec.get("beijingTime") or "").strip()
        loc = str(raw_rec.get("localTime") or "").strip()
        rsn = str(raw_rec.get("reason") or "").strip()
        if bj and loc:
            recommended_send_time = {
                "beijingTime": bj,
                "localTime": loc,
                "reason": rsn,
            }
    return {
        "schemaVersion": 1,
        "recipientEmail": None,
        # Manual bot drafts are freeform text/HTML; clear stale QA binding to prevent send mismatch.
        "qa": None,
        "requestId": ctx.get("requestId"),
        "meeting": saved_meeting,
        "meetingAccountCode": ctx.get("meetingAccountCode") or "",
        "followUpAnchorMailRecordId": int(anchor) if anchor is not None else None,
        "recommendedSendTime": recommended_send_time,
        "outboundAttachmentDraft": {
            "revision": att_revision,
            "items": att_items,
        },
    }


def infer_draft_target(conversation: Dict[str, Any], messages: List[Dict[str, Any]]) -> Dict[str, Any]:
    """Match mailbox-chat.js target selection (lines 6250-6265) so UI opens the saved draft."""
    contact_id = int(conversation["contactId"])
    latest_inbound = conversation.get("latestInbound")
    if not latest_inbound:
        newest_inbound = None
        for msg in messages:
            if msg.get("source") == "INBOUND_PROCESSING":
                if newest_inbound is None or str(msg.get("eventAt", "")) > str(newest_inbound.get("eventAt", "")):
                    newest_inbound = msg
        if newest_inbound is not None:
            latest_inbound = {
                "processingId": int(newest_inbound["id"]),
                "accountCode": str(newest_inbound.get("accountCode") or ""),
            }

    if isinstance(latest_inbound, dict) and latest_inbound.get("processingId") is not None:
        return {
            "contactId": contact_id,
            "kind": "INBOUND",
            "processingId": int(latest_inbound["processingId"]),
            "accountScope": str(latest_inbound.get("accountCode") or ""),
        }

    if int(conversation.get("sentCount") or 0) > 0:
        return {
            "contactId": contact_id,
            "kind": "OUTBOUND",
            "processingId": 0,
            "accountScope": "",
        }

    raise ValueError(f"联系人 {contact_id} 既无入站记录也无已发出站记录，暂不支持创建回复草稿")


def build_save_payload(
    current_detail: Optional[Dict[str, Any]],
    subject: str,
    plain_text: str,
    uploaded_attachments: Optional[List[Dict[str, Any]]] = None,
    clear_attachments: bool = False,
    recommended_send_time: Optional[Dict[str, str]] = None,
    clear_recommended_send_time: bool = False,
) -> Dict[str, Any]:
    detail = current_detail or {}
    version = int(detail.get("version") or 0)
    state = detail.get("state")
    reopen = state in ("SENT", "DISCARDED")
    raw_content = detail.get("content") if state == "ACTIVE" else None
    raw_ctx = raw_content.get("context") if isinstance(raw_content, dict) else None

    normalized_text = normalize_manual_text(plain_text)
    rendered_html = plain_text_to_html(normalized_text)
    clean_subject = subject.strip()
    if not clean_subject:
        clean_subject = (
            str(raw_content.get("subject") or "").strip()
            if isinstance(raw_content, dict)
            else ""
        ) or "Re:"

    latest_expert_email = str(detail.get("expertEmail") or "").strip() or None
    ctx = sanitize_context(raw_ctx, fallback_recipient=latest_expert_email)
    if clear_recommended_send_time:
        ctx["recommendedSendTime"] = None
    elif recommended_send_time is not None:
        bj = str(recommended_send_time.get("beijingTime") or "").strip()
        loc = str(recommended_send_time.get("localTime") or "").strip()
        rsn = str(recommended_send_time.get("reason") or "").strip()
        if not bj or not loc:
            raise ValueError("推荐发送时间需同时提供 beijingTime 与 localTime")
        ctx["recommendedSendTime"] = {"beijingTime": bj, "localTime": loc, "reason": rsn}
    if clear_attachments:
        att_block = ctx["outboundAttachmentDraft"]
        if att_block.get("items"):
            att_block["items"] = []
            att_block["revision"] = int(att_block.get("revision") or 0) + 1
    if uploaded_attachments:
        att_block = ctx["outboundAttachmentDraft"]
        items = list(att_block.get("items") or [])
        existing_ids = {str(it.get("id")) for it in items if it.get("id")}
        added = 0
        for up in uploaded_attachments:
            up_id = str(up["id"])
            if up_id in existing_ids:
                continue
            items.append(
                {
                    "key": f"att-{uuid.uuid4().hex[:12]}",
                    "state": "ready",
                    "id": up_id,
                    "filename": str(up["filename"]),
                    "contentType": str(up["contentType"]),
                    "byteLength": int(up["byteLength"]),
                    "sha256": str(up["sha256"]),
                    "error": None,
                }
            )
            existing_ids.add(up_id)
            added += 1
        if added > 0:
            att_block["revision"] = int(att_block.get("revision") or 0) + 1
            att_block["items"] = items

    return {
        "expectedVersion": version,
        "reopen": reopen,
        "content": {
            "subject": clean_subject,
            "html": rendered_html,
            "text": normalized_text,
            "context": ctx,
        },
    }


def select_best_conversation(items: List[Dict[str, Any]], query: str) -> Dict[str, Any]:
    if not items:
        raise LookupError(f"未找到匹配 '{query}' 的专家会话")
    needle = query.strip().lower()
    for item in items:
        primary = str(item.get("email") or "").strip().lower()
        all_emails = [str(e).strip().lower() for e in (item.get("emails") or [])]
        if needle == primary or needle in all_emails:
            return item
    for item in items:
        if needle == str(item.get("name") or "").strip().lower():
            return item
    return items[0]


def draft_target_query(target: Dict[str, Any]) -> str:
    params = urllib.parse.urlencode(
        {
            "contactId": int(target["contactId"]),
            "kind": str(target["kind"]),
            "processingId": int(target.get("processingId") or 0),
            "accountScope": str(target.get("accountScope") or ""),
        }
    )
    return f"/api/mail/mailbox/drafts/target?{params}"


def safe_attachment_filename(raw_name: Optional[str], attachment_id: int) -> str:
    """Extract a safe local filename without path traversal or control characters."""
    text = str(raw_name or "").strip()
    parts = [p.strip() for p in re.split(r"[/\\]+", text) if p.strip()]
    candidate = parts[-1] if parts else ""
    candidate = re.sub(r"[\x00-\x1f\x7f]+", "", candidate).strip()
    if not candidate or candidate in (".", ".."):
        return f"attachment-{int(attachment_id)}"
    return candidate


def format_inbound_attachment_meta(raw: Dict[str, Any]) -> Dict[str, Any]:
    """Normalize backend AttachmentMetaResponse into a concise metadata dict."""
    att_id = raw.get("id")
    raw_ct = raw.get("contentType")
    content_type = (
        str(raw_ct).split(";", 1)[0].strip().lower()
        if raw_ct is not None and str(raw_ct).strip()
        else None
    )
    file_size = raw.get("fileSize")
    return {
        "id": int(att_id) if att_id is not None else None,
        "filename": str(raw.get("fileName") or ""),
        "contentType": content_type,
        "size": int(file_size) if file_size is not None else None,
    }


def filter_inbound_attachments(
    attachments: List[Dict[str, Any]],
    attachment_ids: Optional[List[int]] = None,
    filenames: Optional[List[str]] = None,
) -> List[Dict[str, Any]]:
    """Filter inbound attachment metadata list by optional attachment IDs and/or filenames."""
    wanted_ids = {int(i) for i in (attachment_ids or [])}
    wanted_names = {str(n).strip().lower() for n in (filenames or []) if str(n).strip()}
    matched: List[Dict[str, Any]] = []
    for item in attachments:
        item_id = int(item["id"])
        item_name = str(item.get("fileName") or "").strip().lower()
        if wanted_ids and item_id not in wanted_ids:
            continue
        if wanted_names and item_name not in wanted_names:
            continue
        matched.append(item)
    return matched


def _unique_dest_path(output_dir: pathlib.Path, filename: str, attachment_id: int, used: set) -> pathlib.Path:
    base_dir = output_dir.resolve()
    candidate_name = filename
    if candidate_name.lower() in used:
        stem = pathlib.Path(filename).stem or f"attachment-{attachment_id}"
        suffix = pathlib.Path(filename).suffix
        candidate_name = f"{stem}_{attachment_id}{suffix}"
    dest = (base_dir / candidate_name).resolve()
    try:
        dest.relative_to(base_dir)
    except ValueError as exc:
        raise ValueError(f"非法附件文件名，超出输出目录: {filename}") from exc
    used.add(candidate_name.lower())
    return dest


def _build_downloaded_entry(
    meta: Dict[str, Any],
    att_id: int,
    raw_filename: str,
    safe_name: str,
    dest_path: pathlib.Path,
    content_bytes: bytes,
    header_content_type: str,
    materialized: bool,
) -> Dict[str, Any]:
    dest_path.write_bytes(content_bytes)
    meta_ct = str(meta.get("contentType") or "").split(";", 1)[0].strip().lower()
    content_type = (
        header_content_type
        if header_content_type and header_content_type != "application/octet-stream"
        else (meta_ct or header_content_type or "application/octet-stream")
    )
    return {
        "id": att_id,
        "filename": raw_filename or safe_name,
        "savedFilename": dest_path.name,
        "localPath": str(dest_path),
        "contentType": content_type,
        "size": len(content_bytes),
        "sha256": hashlib.sha256(content_bytes).hexdigest(),
        "materialized": materialized,
    }


def _resolve_contact_id_for_materialization(
    client: Any,
    processing_id: int,
    source: str,
    contact_id: Optional[int] = None,
) -> int:
    if contact_id is not None:
        resolved = int(contact_id)
        if resolved <= 0:
            raise ValueError("--contact-id 必须为正整数")
        return resolved
    detail = client.get_mailbox_detail(int(processing_id), source=source)
    raw_contact_id = detail.get("expertContactId") if isinstance(detail, dict) else None
    if raw_contact_id is None or int(raw_contact_id) <= 0:
        raise RuntimeError(
            f"无法从 {source}/{processing_id} 解析 expertContactId，无法自动触发附件拉取"
            "（若该邮件已关联联系人，可显式传入 --contact-id）"
        )
    return int(raw_contact_id)


def _format_material_error_detail(item: Optional[Dict[str, Any]]) -> str:
    if not isinstance(item, dict):
        return ""
    err = item.get("error")
    if not isinstance(err, dict):
        return ""
    parts = [p for p in (err.get("code"), err.get("message")) if p]
    return f": {' - '.join(str(p) for p in parts)}" if parts else ""


def _materialize_and_download_pending(
    client: Any,
    processing_id: int,
    source: str,
    pending: List[Dict[str, Any]],
    contact_id: Optional[int],
    materialize_timeout: float,
    poll_interval: float,
) -> Tuple[int, Dict[int, Dict[str, Any]]]:
    resolved_contact_id = _resolve_contact_id_for_materialization(
        client=client,
        processing_id=processing_id,
        source=source,
        contact_id=contact_id,
    )
    pending_ids = [int(item["att_id"]) for item in pending]
    transfer_resp = client.request_material_transfers(resolved_contact_id, pending_ids)
    resp_items = (transfer_resp or {}).get("items") or []
    resp_by_id = {
        int(it["attachmentId"]): it
        for it in resp_items
        if isinstance(it, dict) and it.get("attachmentId") is not None
    }

    completed: Dict[int, Dict[str, Any]] = {}
    remaining: Dict[int, Dict[str, Any]] = {}
    for entry in pending:
        att_id = int(entry["att_id"])
        item_resp = resp_by_id.get(att_id) or {}
        item_state = item_resp.get("state")
        if item_state in TERMINAL_MATERIAL_ERROR_STATES:
            raise RuntimeError(f"附件 {att_id} 触发拉取后状态为 {item_state}，无法下载")
        if item_state is None:
            try:
                content_bytes, header_ct = client.download_inbound_attachment(att_id)
                completed[att_id] = _build_downloaded_entry(
                    meta=entry["meta"],
                    att_id=att_id,
                    raw_filename=entry["raw_filename"],
                    safe_name=entry["safe_name"],
                    dest_path=entry["dest_path"],
                    content_bytes=content_bytes,
                    header_content_type=header_ct,
                    materialized=True,
                )
                continue
            except MaterialNotReadyError as exc:
                raise RuntimeError(
                    f"附件 {att_id} 无可用远端来源或未能入队拉取 (state={exc.state}): {exc.detail_message}"
                ) from exc
        if item_state == "STORED":
            try:
                content_bytes, header_ct = client.download_inbound_attachment(att_id)
                completed[att_id] = _build_downloaded_entry(
                    meta=entry["meta"],
                    att_id=att_id,
                    raw_filename=entry["raw_filename"],
                    safe_name=entry["safe_name"],
                    dest_path=entry["dest_path"],
                    content_bytes=content_bytes,
                    header_content_type=header_ct,
                    materialized=True,
                )
                continue
            except MaterialNotReadyError as exc:
                if exc.state in TERMINAL_MATERIAL_ERROR_STATES:
                    raise RuntimeError(
                        f"附件 {att_id} 拉取失败 (state={exc.state}): {exc.detail_message}"
                    ) from exc
                item_state = exc.state or item_state

        remaining[att_id] = {
            **entry,
            "state": item_state or entry.get("initial_state"),
        }

    deadline = time.monotonic() + float(materialize_timeout)
    while remaining:
        now = time.monotonic()
        wait_seconds = min(float(poll_interval), max(0.0, deadline - now))
        if wait_seconds > 0:
            time.sleep(wait_seconds)

        materials_by_id: Dict[int, Dict[str, Any]] = {}
        try:
            page = client.list_expert_materials(
                resolved_contact_id,
                source=source,
                source_id=int(processing_id),
                page=0,
                size=100,
            )
            for mat in (page or {}).get("items") or []:
                if isinstance(mat, dict) and mat.get("attachmentId") is not None:
                    materials_by_id[int(mat["attachmentId"])] = mat
        except Exception:  # noqa: BLE001
            materials_by_id = {}

        for att_id in list(remaining.keys()):
            entry = remaining[att_id]
            mat = materials_by_id.get(att_id)
            if mat is not None:
                st = str(mat.get("storageState") or "")
                entry["state"] = st or entry.get("state")
                if st in TERMINAL_MATERIAL_ERROR_STATES:
                    raise RuntimeError(
                        f"附件 {att_id} 拉取失败 (state={st}){_format_material_error_detail(mat)}"
                    )
                if st != "STORED":
                    continue
                try:
                    content_bytes, header_ct = client.download_inbound_attachment(att_id)
                except MaterialNotReadyError as exc:
                    entry["state"] = exc.state or st
                    if exc.state in TERMINAL_MATERIAL_ERROR_STATES:
                        raise RuntimeError(
                            f"附件 {att_id} 拉取失败 (state={exc.state}): {exc.detail_message}"
                        ) from exc
                    continue
                completed[att_id] = _build_downloaded_entry(
                    meta=entry["meta"],
                    att_id=att_id,
                    raw_filename=entry["raw_filename"],
                    safe_name=entry["safe_name"],
                    dest_path=entry["dest_path"],
                    content_bytes=content_bytes,
                    header_content_type=header_ct,
                    materialized=True,
                )
                del remaining[att_id]
            else:
                try:
                    content_bytes, header_ct = client.download_inbound_attachment(att_id)
                except MaterialNotReadyError as exc:
                    entry["state"] = exc.state or entry.get("state")
                    if exc.state in TERMINAL_MATERIAL_ERROR_STATES:
                        raise RuntimeError(
                            f"附件 {att_id} 拉取失败 (state={exc.state}): {exc.detail_message}"
                        ) from exc
                    continue
                completed[att_id] = _build_downloaded_entry(
                    meta=entry["meta"],
                    att_id=att_id,
                    raw_filename=entry["raw_filename"],
                    safe_name=entry["safe_name"],
                    dest_path=entry["dest_path"],
                    content_bytes=content_bytes,
                    header_content_type=header_ct,
                    materialized=True,
                )
                del remaining[att_id]

        if not remaining:
            break
        if time.monotonic() >= deadline:
            state_summary = ", ".join(
                f"id={aid}(state={info.get('state')})" for aid, info in remaining.items()
            )
            raise RuntimeError(
                f"等待附件拉取就绪超时 ({materialize_timeout:g}s): {state_summary}"
            )

    return resolved_contact_id, completed


def download_inbound_attachments(
    client: Any,
    processing_id: int,
    output_dir: pathlib.Path,
    source: str = "INBOUND_PROCESSING",
    attachment_ids: Optional[List[int]] = None,
    filenames: Optional[List[str]] = None,
    contact_id: Optional[int] = None,
    auto_materialize: bool = True,
    materialize_timeout: float = DEFAULT_MATERIALIZE_TIMEOUT_SECONDS,
    poll_interval: float = DEFAULT_MATERIALIZE_POLL_INTERVAL_SECONDS,
) -> Dict[str, Any]:
    if int(processing_id) <= 0:
        raise ValueError("--processing-id 必须为正整数")
    if source not in ALLOWED_ATTACHMENT_SOURCES:
        raise ValueError(f"不支持的 source: {source}")
    if contact_id is not None and int(contact_id) <= 0:
        raise ValueError("--contact-id 必须为正整数")
    if float(materialize_timeout) <= 0:
        raise ValueError("--materialize-timeout 必须大于 0")
    if float(poll_interval) <= 0:
        raise ValueError("--poll-interval 必须大于 0")
    if output_dir.exists() and not output_dir.is_dir():
        raise ValueError(f"输出路径不是目录: {output_dir}")

    available = client.list_inbound_attachments(int(processing_id), source=source)
    has_filters = bool(attachment_ids) or bool(filenames)
    selected = filter_inbound_attachments(available, attachment_ids=attachment_ids, filenames=filenames)
    if has_filters and not selected:
        avail_desc = ", ".join(
            f"id={a.get('id')} ({a.get('fileName')})" for a in available
        ) or "无可用附件"
        raise LookupError(
            f"在 {source}/{processing_id} 中未找到匹配过滤条件的附件。可用附件: {avail_desc}"
        )

    output_dir.mkdir(parents=True, exist_ok=True)
    resolved_dir = output_dir.resolve()
    used_names: set = set()
    downloaded_by_index: Dict[int, Dict[str, Any]] = {}
    pending_not_ready: List[Dict[str, Any]] = []

    for idx, meta in enumerate(selected):
        att_id = int(meta["id"])
        raw_filename = str(meta.get("fileName") or "")
        safe_name = safe_attachment_filename(raw_filename, att_id)
        dest_path = _unique_dest_path(resolved_dir, safe_name, att_id, used_names)

        try:
            content_bytes, header_content_type = client.download_inbound_attachment(att_id)
        except MaterialNotReadyError as exc:
            if not auto_materialize:
                raise
            pending_not_ready.append(
                {
                    "index": idx,
                    "att_id": att_id,
                    "meta": meta,
                    "raw_filename": raw_filename,
                    "safe_name": safe_name,
                    "dest_path": dest_path,
                    "initial_state": exc.state,
                }
            )
            continue

        downloaded_by_index[idx] = _build_downloaded_entry(
            meta=meta,
            att_id=att_id,
            raw_filename=raw_filename,
            safe_name=safe_name,
            dest_path=dest_path,
            content_bytes=content_bytes,
            header_content_type=header_content_type,
            materialized=False,
        )

    materialized_count = 0
    if pending_not_ready:
        _, materialized_map = _materialize_and_download_pending(
            client=client,
            processing_id=int(processing_id),
            source=source,
            pending=pending_not_ready,
            contact_id=contact_id,
            materialize_timeout=float(materialize_timeout),
            poll_interval=float(poll_interval),
        )
        for entry in pending_not_ready:
            downloaded_by_index[entry["index"]] = materialized_map[int(entry["att_id"])]
            materialized_count += 1

    downloaded = [downloaded_by_index[i] for i in range(len(selected))]

    return {
        "status": "OK",
        "source": source,
        "processingId": int(processing_id),
        "outputDir": str(resolved_dir),
        "totalAvailable": len(available),
        "downloadedCount": len(downloaded),
        "materializedCount": materialized_count,
        "attachments": downloaded,
    }


class MailboxApiClient:
    def __init__(self, base_url: str, username: str, password: str, timeout: int = 20):
        self.base_url = base_url.rstrip("/")
        self.username = username
        self.password = password
        self.timeout = timeout
        self.cookies = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookies))

    def request_json(self, method: str, path: str, body: Optional[Dict[str, Any]] = None) -> Any:
        url = f"{self.base_url}{path}"
        data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
        headers = {"Accept": "application/json"}
        if data is not None:
            headers["Content-Type"] = "application/json; charset=utf-8"
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with self.opener.open(req, timeout=self.timeout) as resp:
                raw = resp.read().decode("utf-8")
                return json.loads(raw) if raw.strip() else None
        except urllib.error.HTTPError as exc:
            err_body = exc.read().decode("utf-8", errors="replace")
            raise RuntimeError(f"HTTP {exc.code} {method} {path}: {err_body}") from exc

    def login(self) -> Dict[str, Any]:
        return self.request_json(
            "POST",
            "/api/auth/login",
            {"username": self.username, "password": self.password},
        )

    def get_mailbox_detail(
        self, processing_id: int, source: str = "INBOUND_PROCESSING"
    ) -> Dict[str, Any]:
        if source not in ALLOWED_ATTACHMENT_SOURCES:
            raise ValueError(f"Unsupported attachment source: {source}")
        path = f"/api/mail/mailbox/{source}/{int(processing_id)}"
        data = self.request_json("GET", path)
        if not isinstance(data, dict):
            raise RuntimeError(f"Unexpected mailbox detail response from GET {path}: {data!r}")
        return data

    def request_material_transfers(
        self, contact_id: int, attachment_ids: List[int]
    ) -> Dict[str, Any]:
        cid = int(contact_id)
        if cid <= 0:
            raise ValueError("contact_id must be positive")
        distinct_ids = list(dict.fromkeys(int(i) for i in attachment_ids if int(i) > 0))
        if not distinct_ids:
            raise ValueError("attachment_ids must not be empty")
        path = f"/api/expert-contacts/{cid}/materials/transfers"
        data = self.request_json("POST", path, {"attachmentIds": distinct_ids})
        if not isinstance(data, dict):
            raise RuntimeError(f"Unexpected transfer response from POST {path}: {data!r}")
        return data

    def list_expert_materials(
        self,
        contact_id: int,
        source: Optional[str] = None,
        source_id: Optional[int] = None,
        page: int = 0,
        size: int = 100,
    ) -> Dict[str, Any]:
        cid = int(contact_id)
        if cid <= 0:
            raise ValueError("contact_id must be positive")
        params: Dict[str, Any] = {"page": int(page), "size": int(size)}
        if source is not None or source_id is not None:
            if source is None or source_id is None:
                raise ValueError("source and source_id must be provided together")
            if source not in ALLOWED_ATTACHMENT_SOURCES:
                raise ValueError(f"Unsupported attachment source: {source}")
            params["source"] = source
            params["sourceId"] = int(source_id)
        query = urllib.parse.urlencode(params)
        path = f"/api/expert-contacts/{cid}/materials?{query}"
        data = self.request_json("GET", path)
        if not isinstance(data, dict):
            raise RuntimeError(f"Unexpected materials response from GET {path}: {data!r}")
        return data

    def list_inbound_attachments(
        self, processing_id: int, source: str = "INBOUND_PROCESSING"
    ) -> List[Dict[str, Any]]:
        if source not in ALLOWED_ATTACHMENT_SOURCES:
            raise ValueError(f"Unsupported attachment source: {source}")
        path = f"/api/mail/mailbox/{source}/{int(processing_id)}/attachments"
        data = self.request_json("GET", path)
        if not isinstance(data, list):
            raise RuntimeError(f"Unexpected attachment list response from GET {path}: {data!r}")
        return data

    def download_inbound_attachment(self, attachment_id: int) -> Tuple[bytes, str]:
        path = f"/api/mail/mailbox/attachments/{int(attachment_id)}/download"
        url = f"{self.base_url}{path}"
        headers = {"Accept": "*/*"}
        req = urllib.request.Request(url, headers=headers, method="GET")
        try:
            with self.opener.open(req, timeout=max(self.timeout, 60)) as resp:
                raw_bytes = resp.read()
                content_type = ""
                if resp.headers is not None:
                    raw_ct = resp.headers.get("Content-Type") or ""
                    content_type = raw_ct.split(";", 1)[0].strip().lower()
                return raw_bytes, content_type
        except urllib.error.HTTPError as exc:
            err_body = exc.read().decode("utf-8", errors="replace")
            if exc.code == 409:
                try:
                    err_json = json.loads(err_body)
                except ValueError:
                    err_json = None
                if isinstance(err_json, dict) and err_json.get("code") == "MATERIAL_NOT_READY":
                    raise MaterialNotReadyError(
                        attachment_id=int(attachment_id),
                        state=err_json.get("state"),
                        detail_message=str(err_json.get("message") or ""),
                    ) from exc
            raise RuntimeError(f"HTTP {exc.code} GET {path}: {err_body}") from exc

    def upload_outbound_attachment(self, contact_id: int, file_path: pathlib.Path) -> Dict[str, Any]:
        if not file_path.is_file():
            raise FileNotFoundError(f"附件文件不存在: {file_path}")
        raw_bytes = file_path.read_bytes()
        ext = file_path.suffix.lower()
        explicit_mimes = {
            ".pdf": "application/pdf",
            ".pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            ".docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            ".xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            ".zip": "application/zip",
        }
        mime = explicit_mimes.get(ext) or mimetypes.guess_type(file_path.name)[0] or "application/octet-stream"
        boundary = f"----MailbotBoundary{uuid.uuid4().hex}"
        safe_name = file_path.name.replace('"', "")
        body = (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="file"; filename="{safe_name}"\r\n'
            f"Content-Type: {mime}\r\n\r\n"
        ).encode("utf-8") + raw_bytes + f"\r\n--{boundary}--\r\n".encode("utf-8")
        path = f"/api/mail/conversations/{int(contact_id)}/outbound-attachments"
        url = f"{self.base_url}{path}"
        headers = {
            "Accept": "application/json",
            "Content-Type": f"multipart/form-data; boundary={boundary}",
        }
        req = urllib.request.Request(url, data=body, headers=headers, method="POST")
        try:
            with self.opener.open(req, timeout=max(self.timeout, 60)) as resp:
                raw = resp.read().decode("utf-8")
                return json.loads(raw)
        except urllib.error.HTTPError as exc:
            err_body = exc.read().decode("utf-8", errors="replace")
            raise RuntimeError(f"HTTP {exc.code} POST {path}: {err_body}") from exc


def _require_client(env_file: Optional[str]) -> MailboxApiClient:
    cfg = load_env_file(pathlib.Path(env_file) if env_file else None)
    base_url = cfg.get("MAILBOT_BASE_URL", "").strip()
    username = cfg.get("MAILBOT_USERNAME", "").strip()
    password = cfg.get("MAILBOT_PASSWORD", "").strip()
    timeout = int(cfg.get("MAILBOT_TIMEOUT", "20"))
    if not base_url or not username or not password:
        raise SystemExit(
            "缺少后台连接配置。请复制 "
            f"{SCRIPT_DIR / '.env.mailbot.example'} 为 {SCRIPT_DIR / '.env.mailbot'} "
            "并填写 MAILBOT_BASE_URL、MAILBOT_USERNAME、MAILBOT_PASSWORD。"
        )
    client = MailboxApiClient(base_url=base_url, username=username, password=password, timeout=timeout)
    client.login()
    return client


def cmd_fetch_thread(args: argparse.Namespace) -> None:
    client = _require_client(args.env_file)
    encoded_q = urllib.parse.urlencode({"q": args.query.strip(), "page": 0, "size": 20})
    conv_resp = client.request_json("GET", f"/api/mail/mailbox/conversations?{encoded_q}")
    items = conv_resp.get("items") or []
    chosen = select_best_conversation(items, args.query)
    contact_id = int(chosen["contactId"])

    msg_resp = client.request_json(
        "GET",
        f"/api/mail/mailbox/conversations/{contact_id}/messages?limit={int(args.limit)}",
    )
    messages = msg_resp.get("items") or []
    # Sort chronologically (oldest -> newest) for clear reading
    messages_sorted = sorted(messages, key=lambda m: str(m.get("eventAt") or ""))

    draft_target = None
    existing_draft = None
    try:
        draft_target = infer_draft_target(chosen, messages_sorted)
        existing_draft = client.request_json("GET", draft_target_query(draft_target))
    except Exception as exc:  # noqa: BLE001
        existing_draft = {"warning": str(exc)}

    formatted_messages: List[Dict[str, Any]] = []
    for m in messages_sorted:
        inbound_attachments: List[Dict[str, Any]] = []
        if (
            m.get("direction") == "INBOUND"
            and m.get("source") in ALLOWED_ATTACHMENT_SOURCES
            and m.get("id") is not None
            and (int(m.get("attachmentCount") or 0) > 0 or bool(m.get("firstAttachmentNames")))
        ):
            try:
                raw_atts = client.list_inbound_attachments(int(m["id"]), source=str(m["source"]))
                inbound_attachments = [format_inbound_attachment_meta(a) for a in raw_atts]
            except Exception:  # noqa: BLE001
                inbound_attachments = []
        formatted_messages.append(
            {
                "id": m.get("id"),
                "source": m.get("source"),
                "direction": m.get("direction"),
                "accountCode": m.get("accountCode"),
                "eventAt": m.get("eventAt"),
                "subject": m.get("subject"),
                "sendStatus": m.get("sendStatus"),
                "processStatus": m.get("processStatus"),
                "inboundAttachmentNames": m.get("firstAttachmentNames") or [],
                "inboundAttachments": inbound_attachments,
                "outboundAttachmentNames": [
                    a.get("filename") for a in (m.get("outboundAttachments") or [])
                ],
                "calendarAttachment": (m.get("calendarAttachment") or {}).get("filename"),
                "body": m.get("cleanedBody") or m.get("body") or "",
            }
        )

    expert_location = None
    try:
        raw_loc = client.request_json("GET", f"/api/mail/contact-locations/{contact_id}")
        if isinstance(raw_loc, dict) and raw_loc.get("configured"):
            expert_location = {
                "countryCode": raw_loc.get("countryCode"),
                "countryLabel": raw_loc.get("countryLabel"),
                "zoneId": raw_loc.get("effectiveZoneId") or raw_loc.get("zoneId"),
                "zoneLabel": raw_loc.get("zoneLabel"),
            }
    except Exception:  # noqa: BLE001
        expert_location = None

    now_bj_dt = datetime.now(timezone(timedelta(hours=8)))
    weekdays_zh = ["周一", "周二", "周三", "周四", "周五", "周六", "周日"]
    now_beijing = f"{now_bj_dt.strftime('%Y-%m-%d %H:%M')}（{weekdays_zh[now_bj_dt.weekday()]}，UTC+08:00）"
    draft_recommended_send_time = None
    if isinstance(existing_draft, dict):
        raw_ctx = (existing_draft.get("content") or {}).get("context")
        if isinstance(raw_ctx, dict) and isinstance(raw_ctx.get("recommendedSendTime"), dict):
            draft_recommended_send_time = raw_ctx.get("recommendedSendTime")

    result = {
        "matchedCandidateCount": len(items),
        "nowBeijing": now_beijing,
        "expertLocation": expert_location,
        "draftRecommendedSendTime": draft_recommended_send_time,
        "conversation": {
            "contactId": contact_id,
            "name": chosen.get("name"),
            "email": chosen.get("email"),
            "emails": chosen.get("emails") or [],
            "orcid": chosen.get("orcid"),
            "currentIndexLevel": chosen.get("currentIndexLevel"),
            "progressStatus": chosen.get("progressStatus"),
            "expertTags": chosen.get("expertTags") or [],
            "accountCodes": chosen.get("accountCodes") or [],
            "receivedCount": chosen.get("receivedCount"),
            "sentCount": chosen.get("sentCount"),
            "pendingCount": chosen.get("pendingCount"),
            "waitingReply": chosen.get("waitingReply"),
            "operatorStatus": chosen.get("operatorStatus"),
            "latestInbound": chosen.get("latestInbound"),
        },
        "currentAiTriage": _fetch_current_ai_triage(client, contact_id, (chosen.get("latestInbound") or {}).get("processingId")),
        "recommendedDraftTarget": draft_target,
        "currentSystemDraft": existing_draft,
        "messages": formatted_messages,
    }
    print(json.dumps(result, ensure_ascii=False, indent=2))


ALLOWED_QUALIFICATION_VERDICTS = (
    "QUALIFIED",
    "PENDING_VERIFICATION",
    "UNSUITABLE_MAJOR",
    "UNSUITABLE_TITLE",
    "FOLLOW_UP_ROUND",
)


def _fetch_current_ai_triage(
    client: Any,
    contact_id: int,
    processing_id: Optional[Any] = None,
) -> Optional[Dict[str, Any]]:
    try:
        qs = f"?processingId={int(processing_id)}" if processing_id else ""
        resp = client.request_json("GET", f"/api/mail/mailbox/ai-triage/conversations/{int(contact_id)}{qs}")
        return resp.get("item") if isinstance(resp, dict) else None
    except Exception:  # noqa: BLE001
        return None


def fetch_pending_for_triage(
    client: Any,
    limit: int = 10,
    unprocessed_only: bool = True,
) -> Dict[str, Any]:
    clamped = max(1, min(int(limit), 20))
    flag = "true" if unprocessed_only else "false"
    path = f"/api/mail/mailbox/ai-triage/pending?limit={clamped}&unprocessedOnly={flag}"
    resp = client.request_json("GET", path)
    return resp if isinstance(resp, dict) else {"batchLimit": clamped, "unprocessedTotal": 0, "returnedCount": 0, "items": []}


def precheck_exit_code(pending_resp: Optional[Dict[str, Any]]) -> int:
    if not isinstance(pending_resp, dict):
        return 1
    total = int(pending_resp.get("unprocessedTotal") or 0)
    return 0 if total > 0 else 1


def build_ai_triage_payload(
    *,
    processing_id: int,
    verdict: str,
    qualification_summary: str,
    inbound_intent_summary: str,
    add_tags: Optional[List[str]] = None,
    mark_following: bool = False,
    country_code: str = "",
    zone_id: str = "",
    subject: str = "",
    body_text: str = "",
    attach_qiming: Optional[bool] = None,
    recommended_send_beijing: str = "",
    recommended_send_local: str = "",
    recommended_send_reason: str = "",
    profile_evidence_text: str = "",
    unconfirmed_gaps: Optional[List[str]] = None,
    reply_chinese_translation: str = "",
    reply_strategy_note: str = "",
    profile_snapshot: Optional[Dict[str, Any]] = None,
) -> Dict[str, Any]:
    pid = int(processing_id)
    if pid <= 0:
        raise ValueError("--processing-id 必须为正整数")
    norm_verdict = str(verdict or "").strip().upper()
    if norm_verdict not in ALLOWED_QUALIFICATION_VERDICTS:
        raise ValueError(f"不支持的 --verdict '{verdict}'，可选值: {', '.join(ALLOWED_QUALIFICATION_VERDICTS)}")
    clean_qual = str(qualification_summary or "").strip()
    if not clean_qual:
        raise ValueError("--qualification-summary 不能为空")
    clean_intent = str(inbound_intent_summary or "").strip()
    if not clean_intent:
        raise ValueError("--inbound-intent-summary 不能为空")

    dedup_tags: List[str] = []
    for raw_tag in (add_tags or []):
        t = str(raw_tag or "").strip()
        if t and t not in dedup_tags:
            dedup_tags.append(t)

    loc_obj: Optional[Dict[str, Any]] = None
    cc = str(country_code or "").strip().upper()
    zid = str(zone_id or "").strip()
    if cc or zid:
        if not cc:
            raise ValueError("配置时区时必须提供 --country-code（ISO 二字国家码）")
        loc_obj = {"countryCode": cc, "zoneId": zid or None}

    unsuitable = norm_verdict in ("UNSUITABLE_MAJOR", "UNSUITABLE_TITLE")
    effective_following = bool(mark_following) and not unsuitable

    clean_body = normalize_manual_text(str(body_text or "")).strip()
    clean_subject = str(subject or "").strip()
    draft_obj: Optional[Dict[str, Any]] = None
    if clean_body:
        if unsuitable:
            raise ValueError("判定为不合适（UNSUITABLE_MAJOR / UNSUITABLE_TITLE）时不得同时写入回复草稿")
        if not clean_subject:
            raise ValueError("写入回复草稿时必须提供 --subject")
        rec_bj = str(recommended_send_beijing or "").strip()
        rec_loc = str(recommended_send_local or "").strip()
        rec_rsn = str(recommended_send_reason or "").strip()
        rec_obj: Optional[Dict[str, str]] = None
        if rec_bj or rec_loc or rec_rsn:
            if not rec_bj or not rec_loc:
                raise ValueError("写入推荐发送时间需同时提供 --recommended-send-beijing 与 --recommended-send-local")
            rec_obj = {"beijingTime": rec_bj, "localTime": rec_loc, "reason": rec_rsn}
        draft_obj = {
            "subject": clean_subject,
            "body": clean_body,
            "attachQiming": attach_qiming,
            "meeting": None,
            "recommendedSendTime": rec_obj,
        }

    gaps = [str(g).strip() for g in (unconfirmed_gaps or []) if str(g).strip()]
    payload: Dict[str, Any] = {
        "processingId": pid,
        "addTags": dedup_tags,
        "markFollowing": effective_following,
        "location": loc_obj,
        "draft": draft_obj,
        "aiReport": {
            "qualificationVerdict": norm_verdict,
            "qualificationSummary": clean_qual,
            "profileEvidenceText": str(profile_evidence_text or "").strip() or None,
            "inboundIntentSummary": clean_intent,
            "unconfirmedGaps": gaps,
            "replyChineseTranslation": str(reply_chinese_translation or "").strip() or None,
            "replyStrategyNote": str(reply_strategy_note or "").strip() or None,
        },
    }
    if profile_snapshot:
        payload["profileSnapshot"] = profile_snapshot
    return payload


def cmd_list_pending(args: argparse.Namespace) -> None:
    client = _require_client(args.env_file)
    unprocessed_only = not bool(getattr(args, "include_processed", False))
    resp = fetch_pending_for_triage(client, limit=int(args.limit), unprocessed_only=unprocessed_only)
    if getattr(args, "has_any", False):
        code = precheck_exit_code(resp)
        print(json.dumps({"unprocessedTotal": resp.get("unprocessedTotal", 0), "hasAny": code == 0}, ensure_ascii=False))
        raise SystemExit(code)
    print(json.dumps(resp, ensure_ascii=False, indent=2))


def cmd_apply_ai_triage(args: argparse.Namespace) -> None:
    body_text = pathlib.Path(args.body_file).read_text(encoding="utf-8") if args.body_file else ""
    evidence_text = (
        pathlib.Path(args.evidence_file).read_text(encoding="utf-8")
        if getattr(args, "evidence_file", "")
        else str(getattr(args, "evidence", "") or "")
    )
    translation_text = (
        pathlib.Path(args.translation_file).read_text(encoding="utf-8")
        if getattr(args, "translation_file", "")
        else str(getattr(args, "translation", "") or "")
    )
    attach_qiming: Optional[bool] = None
    if getattr(args, "attach_qiming", False):
        attach_qiming = True
    elif getattr(args, "no_attach_qiming", False):
        attach_qiming = False

    profile_snapshot: Dict[str, Any] = {}
    if getattr(args, "profile_snapshot_file", ""):
        raw_ps = json.loads(pathlib.Path(args.profile_snapshot_file).read_text(encoding="utf-8"))
        if not isinstance(raw_ps, dict):
            raise SystemExit("--profile-snapshot-file 必须是 JSON 对象")
        profile_snapshot.update({k: v for k, v in raw_ps.items() if v is not None})
    for arg_name, field_key in [
        ("professional_title", "professionalTitle"),
        ("research_ability", "researchAbility"),
        ("source_country", "sourceCountry"),
        ("nationality", "nationality"),
    ]:
        val = str(getattr(args, arg_name, "") or "").strip()
        if val:
            profile_snapshot[field_key] = val.upper() if field_key == "researchAbility" else val
    if getattr(args, "overseas_chinese", False):
        profile_snapshot["overseasChinese"] = True

    try:
        payload = build_ai_triage_payload(
            processing_id=int(args.processing_id),
            verdict=args.verdict,
            qualification_summary=args.qualification_summary,
            inbound_intent_summary=args.inbound_intent_summary,
            add_tags=args.add_tag,
            mark_following=bool(args.mark_following),
            country_code=args.country_code,
            zone_id=args.zone_id,
            subject=args.subject,
            body_text=body_text,
            attach_qiming=attach_qiming,
            recommended_send_beijing=args.recommended_send_beijing,
            recommended_send_local=args.recommended_send_local,
            recommended_send_reason=args.recommended_send_reason,
            profile_evidence_text=evidence_text,
            unconfirmed_gaps=args.gap,
            reply_chinese_translation=translation_text,
            reply_strategy_note=args.strategy_note,
            profile_snapshot=profile_snapshot or None,
        )
    except ValueError as exc:
        raise SystemExit(str(exc)) from exc

    client = _require_client(args.env_file)
    saved = client.request_json("POST", f"/api/mail/mailbox/conversations/{int(args.contact_id)}/ai-triage", payload)
    print(json.dumps({"status": "APPLIED", "triage": saved}, ensure_ascii=False, indent=2))


def cmd_download_attachments(args: argparse.Namespace) -> None:
    if int(args.processing_id) <= 0:
        raise SystemExit("--processing-id 必须为正整数")
    client = _require_client(args.env_file)
    try:
        summary = download_inbound_attachments(
            client=client,
            processing_id=int(args.processing_id),
            output_dir=pathlib.Path(args.output_dir),
            source=args.source,
            attachment_ids=args.attachment_id,
            filenames=args.filename,
            contact_id=args.contact_id,
            auto_materialize=not bool(args.no_materialize),
            materialize_timeout=float(args.materialize_timeout),
            poll_interval=float(args.poll_interval),
        )
    except (ValueError, LookupError, RuntimeError) as exc:
        raise SystemExit(str(exc)) from exc
    print(json.dumps(summary, ensure_ascii=False, indent=2))


def cmd_save_draft(args: argparse.Namespace) -> None:
    target = {
        "contactId": int(args.contact_id),
        "kind": args.kind,
        "processingId": int(args.processing_id),
        "accountScope": args.account_scope.strip(),
    }
    if target["kind"] == "INBOUND" and (target["processingId"] <= 0 or not target["accountScope"]):
        raise SystemExit("INBOUND 草稿必须提供有效的 --processing-id (>0) 与 --account-scope")
    if target["kind"] == "OUTBOUND" and target["processingId"] != 0:
        raise SystemExit("OUTBOUND 草稿的 --processing-id 必须为 0")

    client = _require_client(args.env_file)
    target_path = draft_target_query(target)
    current_detail = client.request_json("GET", target_path)

    if args.body_file:
        body_text = pathlib.Path(args.body_file).read_text(encoding="utf-8")
    else:
        raw_content = current_detail.get("content") if current_detail.get("state") == "ACTIVE" else None
        body_text = str((raw_content or {}).get("text") or "")
    if not body_text.strip():
        raise SystemExit("草稿正文不能为空")

    attach_paths = [pathlib.Path(p) for p in (args.attach or [])]
    uploaded_attachments: List[Dict[str, Any]] = []
    if attach_paths:
        existing_items = (
            (((current_detail.get("content") or {}).get("context") or {}).get("outboundAttachmentDraft") or {}).get("items")
            or []
        ) if current_detail.get("state") == "ACTIVE" else []
        existing_sigs = {
            (str(it.get("filename") or ""), str(it.get("sha256") or ""))
            for it in existing_items
            if it.get("state") == "ready"
        }
        for fp in attach_paths:
            if not fp.is_file():
                raise SystemExit(f"待挂载附件不存在: {fp}")
            file_sha = hashlib.sha256(fp.read_bytes()).hexdigest()
            if (fp.name, file_sha) in existing_sigs:
                continue
            uploaded_attachments.append(client.upload_outbound_attachment(target["contactId"], fp))

    rec_bj = str(getattr(args, "recommended_send_beijing", "") or "").strip()
    rec_loc = str(getattr(args, "recommended_send_local", "") or "").strip()
    rec_reason = str(getattr(args, "recommended_send_reason", "") or "").strip()
    clear_rec = bool(getattr(args, "clear_recommended_send_time", False))
    rec_obj: Optional[Dict[str, str]] = None
    if not clear_rec and (rec_bj or rec_loc or rec_reason):
        if not rec_bj or not rec_loc:
            raise SystemExit("写入推荐发送时间需同时提供 --recommended-send-beijing 与 --recommended-send-local")
        rec_obj = {"beijingTime": rec_bj, "localTime": rec_loc, "reason": rec_reason}

    payload = build_save_payload(
        current_detail=current_detail,
        subject=args.subject or "",
        plain_text=body_text,
        uploaded_attachments=uploaded_attachments,
        clear_attachments=bool(getattr(args, "clear_attachments", False)),
        recommended_send_time=rec_obj,
        clear_recommended_send_time=clear_rec,
    )
    saved = client.request_json("PUT", target_path, payload)
    saved_items = (
        (((saved.get("content") or {}).get("context") or {}).get("outboundAttachmentDraft") or {}).get("items")
        or []
    )
    summary = {
        "status": "SAVED",
        "draftId": saved.get("id"),
        "version": saved.get("version"),
        "state": saved.get("state"),
        "target": saved.get("target"),
        "expertName": saved.get("expertName"),
        "expertEmail": saved.get("expertEmail"),
        "subject": (saved.get("content") or {}).get("subject"),
        "attachmentsSendable": saved.get("attachmentsSendable"),
        "attachedFiles": [it.get("filename") for it in saved_items if it.get("state") == "ready"],
        "preservedAttachmentCount": len(saved_items),
        "recommendedSendTime": (((saved.get("content") or {}).get("context") or {}).get("recommendedSendTime")),
        "updatedAt": saved.get("updatedAt"),
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Qingfei Expert Mailbox Thread Reader, Attachment Downloader & Draft Saver"
    )
    parser.add_argument("--env-file", default=None, help="Optional path to .env.mailbot")
    sub = parser.add_subparsers(dest="command", required=True)

    p_fetch = sub.add_parser("fetch-thread", help="Read expert conversation thread & current draft state")
    p_fetch.add_argument("--query", required=True, help="Expert email or full name")
    p_fetch.add_argument("--limit", type=int, default=50, help="Max messages to load (default: 50)")
    p_fetch.add_argument("--env-file", default=argparse.SUPPRESS, help="Optional path to .env.mailbot")
    p_fetch.set_defaults(func=cmd_fetch_thread)

    p_download = sub.add_parser(
        "download-attachments",
        help="Read-only download of inbound email attachments to a local directory",
    )
    p_download.add_argument(
        "--processing-id",
        type=int,
        required=True,
        help="inbound_mail_processing.id (or mail_record.id when --source MAIL_RECORD)",
    )
    p_download.add_argument("--output-dir", required=True, help="Local directory to save downloaded attachments")
    p_download.add_argument(
        "--attachment-id",
        type=int,
        action="append",
        default=[],
        help="Optional attachment ID filter (repeatable)",
    )
    p_download.add_argument(
        "--filename",
        action="append",
        default=[],
        help="Optional exact filename filter, case-insensitive (repeatable)",
    )
    p_download.add_argument(
        "--source",
        choices=list(ALLOWED_ATTACHMENT_SOURCES),
        default="INBOUND_PROCESSING",
        help="Mailbox message source (default: INBOUND_PROCESSING)",
    )
    p_download.add_argument(
        "--contact-id",
        type=int,
        default=None,
        help="Optional expertContactId for auto-materializing METADATA_ONLY attachments (auto-resolved if omitted)",
    )
    p_download.add_argument(
        "--no-materialize",
        action="store_true",
        help="Do not auto-trigger material transfer when an attachment is MATERIAL_NOT_READY / METADATA_ONLY",
    )
    p_download.add_argument(
        "--materialize-timeout",
        type=float,
        default=DEFAULT_MATERIALIZE_TIMEOUT_SECONDS,
        help=f"Max seconds to wait for attachment materialization (default: {int(DEFAULT_MATERIALIZE_TIMEOUT_SECONDS)})",
    )
    p_download.add_argument(
        "--poll-interval",
        type=float,
        default=DEFAULT_MATERIALIZE_POLL_INTERVAL_SECONDS,
        help=f"Polling interval in seconds during materialization (default: {DEFAULT_MATERIALIZE_POLL_INTERVAL_SECONDS:g})",
    )
    p_download.add_argument("--env-file", default=argparse.SUPPRESS, help="Optional path to .env.mailbot")
    p_download.set_defaults(func=cmd_download_attachments)

    p_save = sub.add_parser("save-draft", help="Save reply draft to mailbox after explicit user confirmation")
    p_save.add_argument("--contact-id", type=int, required=True, help="Target contactId")
    p_save.add_argument("--kind", choices=["INBOUND", "OUTBOUND"], required=True, help="Draft target kind")
    p_save.add_argument("--processing-id", type=int, default=0, help="inbound_mail_processing.id (0 for OUTBOUND)")
    p_save.add_argument("--account-scope", default="", help="Sender accountCode (required for INBOUND)")
    p_save.add_argument("--subject", default="", help="Draft email subject (optional if updating active draft)")
    p_save.add_argument("--body-file", default="", help="Path to plain-text draft file (optional if only attaching files)")
    p_save.add_argument("--attach", action="append", default=[], help="Local file path to upload & attach (repeatable)")
    p_save.add_argument("--clear-attachments", action="store_true", help="Clear existing outbound attachments from the draft")
    p_save.add_argument("--recommended-send-beijing", default="", help="Optional recommended Beijing send time, e.g. 12-28（周一）16:00")
    p_save.add_argument("--recommended-send-local", default="", help="Optional recommended expert local send time, e.g. 12-28（周一）09:00（贝尔格莱德）")
    p_save.add_argument("--recommended-send-reason", default="", help="Optional short rationale for the recommended send time")
    p_save.add_argument("--clear-recommended-send-time", action="store_true", help="Clear existing recommendedSendTime from the draft")
    p_save.add_argument("--env-file", default=argparse.SUPPRESS, help="Optional path to .env.mailbot")
    p_save.set_defaults(func=cmd_save_draft)

    p_pending = sub.add_parser(
        "list-pending",
        help="List pending (MANUAL_REVIEW) experts for batch AI triage (default batch limit: 10)",
    )
    p_pending.add_argument("--limit", type=int, default=10, help="Batch limit (default: 10, max: 20)")
    p_pending.add_argument(
        "--include-processed",
        action="store_true",
        help="Include pending experts that already have an AI triage record or human draft",
    )
    p_pending.add_argument(
        "--has-any",
        action="store_true",
        help="Zero-token precheck mode: exit 0 when unprocessedTotal > 0, exit 1 when 0",
    )
    p_pending.add_argument("--env-file", default=argparse.SUPPRESS, help="Optional path to .env.mailbot")
    p_pending.set_defaults(func=cmd_list_pending)

    p_triage = sub.add_parser(
        "apply-ai-triage",
        help="Apply AI triage tags, FOLLOWING status, timezone, optional English reply draft, and AI change explanation",
    )
    p_triage.add_argument("--contact-id", type=int, required=True, help="Target contactId")
    p_triage.add_argument("--processing-id", type=int, required=True, help="Target inbound_mail_processing.id")
    p_triage.add_argument("--verdict", choices=list(ALLOWED_QUALIFICATION_VERDICTS), required=True, help="Qualification verdict")
    p_triage.add_argument("--qualification-summary", required=True, help="Concise Chinese qualification summary")
    p_triage.add_argument("--inbound-intent-summary", required=True, help="Chinese distillation of latest unread inbound mail")
    p_triage.add_argument("--add-tag", action="append", default=[], help="Chinese tag to add on current ES level (repeatable)")
    p_triage.add_argument("--mark-following", action="store_true", help="Mark mailbox progressStatus as FOLLOWING (跟进中)")
    p_triage.add_argument("--country-code", default="", help="Optional ISO-2 country code for timezone config (e.g. FR)")
    p_triage.add_argument("--zone-id", default="", help="Optional IANA timezone ID (e.g. Europe/Paris)")
    p_triage.add_argument("--subject", default="", help="Optional reply draft subject")
    p_triage.add_argument("--body-file", default="", help="Optional plain-text English reply draft file")
    p_triage.add_argument("--attach-qiming", action="store_true", help="Attach built-in Qiming_Program_Information.pdf")
    p_triage.add_argument("--no-attach-qiming", action="store_true", help="Explicitly disable auto-attaching Qiming PDF")
    p_triage.add_argument("--recommended-send-beijing", default="", help="Optional recommended Beijing send time")
    p_triage.add_argument("--recommended-send-local", default="", help="Optional recommended expert local send time")
    p_triage.add_argument("--recommended-send-reason", default="", help="Optional recommended send rationale")
    p_triage.add_argument("--evidence", default="", help="Optional 7-item profile evidence markdown/text")
    p_triage.add_argument("--evidence-file", default="", help="Optional path to 7-item profile evidence file")
    p_triage.add_argument("--gap", action="append", default=[], help="Optional unconfirmed QA gap item (repeatable)")
    p_triage.add_argument("--translation", default="", help="Optional Chinese translation of the English reply draft")
    p_triage.add_argument("--translation-file", default="", help="Optional path to Chinese translation file")
    p_triage.add_argument("--strategy-note", default="", help="Optional Chinese reply strategy note")
    p_triage.add_argument("--profile-snapshot-file", default="", help="Optional JSON file for profileSnapshot backfill and V4 priority scoring")
    p_triage.add_argument("--professional-title", default="", help="Optional expert professional title (non-destructive backfill)")
    p_triage.add_argument(
        "--research-ability",
        choices=["VERY_STRONG", "STRONG", "ABOVE_AVERAGE", "AVERAGE", "FAIR", "LOW"],
        default="",
        help="Optional 6-level researchAbility enum (non-destructive backfill)",
    )
    p_triage.add_argument("--source-country", default="", help="Optional source country label in Chinese (non-destructive backfill)")
    p_triage.add_argument("--nationality", default="", help="Optional nationality label in Chinese (non-destructive backfill)")
    p_triage.add_argument("--overseas-chinese", action="store_true", help="Mark expert as overseas Chinese for highest V4 priority")
    p_triage.add_argument("--env-file", default=argparse.SUPPRESS, help="Optional path to .env.mailbot")
    p_triage.set_defaults(func=cmd_apply_ai_triage)
    return parser


def main() -> None:
    parser = build_parser()
    args = parser.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
