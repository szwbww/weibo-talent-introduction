import importlib.util
import io
import json
import pathlib
import tempfile
import unittest
import urllib.error
from contextlib import redirect_stdout
from unittest.mock import MagicMock, patch


SCRIPT_PATH = pathlib.Path(__file__).with_name("mailbox_bot.py")


def load_module():
    spec = importlib.util.spec_from_file_location("mailbox_bot", SCRIPT_PATH)
    if spec is None or spec.loader is None:
        raise ImportError(f"Cannot load {SCRIPT_PATH}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class MailboxBotUnitTest(unittest.TestCase):
    def setUp(self):
        self.bot = load_module()

    def test_normalize_manual_text_and_plain_to_html_preserves_paragraphs_and_raw_urls(self):
        raw = (
            "Dear Dr Aghsami,\r\n\r\n\r\n"
            "1. Official documentation. See the Wikipedia article below.\n\n"
            "https://en.wikipedia.org/wiki/Thousand_Talents_Plan\n\n"
            "Best regards,\nWuWei\nQingfei Tech Talent Team\n"
        )
        normalized = self.bot.normalize_manual_text(raw)
        self.assertEqual(
            normalized,
            "Dear Dr Aghsami,\n\n"
            "1. Official documentation. See the Wikipedia article below.\n\n"
            "https://en.wikipedia.org/wiki/Thousand_Talents_Plan\n\n"
            "Best regards,\nWuWei\nQingfei Tech Talent Team",
        )
        html = self.bot.plain_text_to_html(normalized)
        self.assertEqual(
            html,
            "<div>Dear Dr Aghsami,<br><br>"
            "1. Official documentation. See the Wikipedia article below.<br><br>"
            '<a href="https://en.wikipedia.org/wiki/Thousand_Talents_Plan">'
            "https://en.wikipedia.org/wiki/Thousand_Talents_Plan</a><br><br>"
            "Best regards,<br>WuWei<br>Qingfei Tech Talent Team</div>",
        )

    def test_infer_draft_target_matches_mailbox_chat_inbound_and_outbound_rules(self):
        conv_with_inbound = {
            "contactId": 42,
            "sentCount": 2,
            "latestInbound": {"processingId": 789, "accountCode": "WuWei"},
        }
        self.assertEqual(
            self.bot.infer_draft_target(conv_with_inbound, []),
            {
                "contactId": 42,
                "kind": "INBOUND",
                "processingId": 789,
                "accountScope": "WuWei",
            },
        )

        conv_outbound_only = {
            "contactId": 99,
            "sentCount": 1,
            "latestInbound": None,
        }
        self.assertEqual(
            self.bot.infer_draft_target(conv_outbound_only, []),
            {
                "contactId": 99,
                "kind": "OUTBOUND",
                "processingId": 0,
                "accountScope": "",
            },
        )

    def test_build_save_payload_preserves_active_attachments_and_meeting_and_handles_reopen(self):
        # Case 1: Brand new draft (id=None, version=0)
        new_detail = {"id": None, "version": 0, "state": None, "content": None}
        payload_new = self.bot.build_save_payload(
            current_detail=new_detail,
            subject="Re: Research Collaboration",
            plain_text="Dear Dr Test,\n\nHello.",
        )
        self.assertEqual(payload_new["expectedVersion"], 0)
        self.assertFalse(payload_new["reopen"])
        self.assertEqual(payload_new["content"]["subject"], "Re: Research Collaboration")
        self.assertEqual(payload_new["content"]["context"]["schemaVersion"], 1)
        self.assertEqual(
            payload_new["content"]["context"]["outboundAttachmentDraft"],
            {"revision": 0, "items": []},
        )

        # Case 2: Existing ACTIVE draft with ready PDF attachment & recipientEmail
        active_detail = {
            "id": 15,
            "version": 3,
            "state": "ACTIVE",
            "content": {
                "subject": "Old Subject",
                "html": "<p>Old</p>",
                "text": "Old",
                "context": {
                    "schemaVersion": 1,
                    "recipientEmail": "a.aghsami@ut.ac.ir",
                    "qa": {"ragFactCodes": ["F1"], "ragCorpusFingerprint": "abc", "baselineText": "Old"},
                    "requestId": "req-1",
                    "meeting": {"state": "ready", "revision": 1, "blockHtml": "", "blockText": ""},
                    "meetingAccountCode": "WuWei",
                    "followUpAnchorMailRecordId": None,
                    "outboundAttachmentDraft": {
                        "revision": 2,
                        "items": [
                            {
                                "key": "att-1",
                                "state": "ready",
                                "id": "9001",
                                "filename": "Qiming_Program_Information.pdf",
                                "contentType": "application/pdf",
                                "byteLength": 12345,
                                "sha256": "deadbeef",
                                "error": None,
                                "downloadUrl": "/api/mail/conversations/42/outbound-attachments/9001/download",
                            }
                        ],
                    },
                },
            },
        }
        payload_active = self.bot.build_save_payload(
            current_detail=active_detail,
            subject="Re: Program Overview",
            plain_text="Dear Dr Aghsami,\n\nUpdated body.",
        )
        self.assertEqual(payload_active["expectedVersion"], 3)
        self.assertFalse(payload_active["reopen"])
        ctx = payload_active["content"]["context"]
        self.assertIsNone(ctx["qa"])  # Cleared so manual text doesn't collide with old QA fingerprint
        self.assertIsNone(ctx["recipientEmail"])
        self.assertEqual(ctx["meetingAccountCode"], "WuWei")
        self.assertEqual(len(ctx["outboundAttachmentDraft"]["items"]), 1)
        # downloadUrl stripped because MailReplyDraftContextCodec has FAIL_ON_UNKNOWN_PROPERTIES!
        self.assertNotIn("downloadUrl", ctx["outboundAttachmentDraft"]["items"][0])
        self.assertEqual(ctx["outboundAttachmentDraft"]["items"][0]["id"], "9001")

        # Case 3: Existing SENT draft -> reopen=True
        sent_detail = {"id": 15, "version": 4, "state": "SENT", "content": None}
        payload_sent = self.bot.build_save_payload(
            current_detail=sent_detail,
            subject="Re: Follow up",
            plain_text="Dear Dr Aghsami,\n\nFollowing up.",
        )
        self.assertEqual(payload_sent["expectedVersion"], 4)
        self.assertTrue(payload_sent["reopen"])

    def test_select_best_conversation_prefers_exact_email_match(self):
        items = [
            {"contactId": 1, "name": "Amir Other", "email": "other@ut.ac.ir", "emails": ["other@ut.ac.ir"]},
            {
                "contactId": 2,
                "name": "Amir Aghsami",
                "email": "a.aghsami@ut.ac.ir",
                "emails": ["a.aghsami@ut.ac.ir", "amir@gmail.com"],
            },
        ]
        chosen = self.bot.select_best_conversation(items, "a.aghsami@ut.ac.ir")
        self.assertEqual(chosen["contactId"], 2)

    def test_safe_attachment_filename_strips_traversal_and_control_chars(self):
        self.assertEqual(
            self.bot.safe_attachment_filename("../../etc/passwd", 10),
            "passwd",
        )
        self.assertEqual(
            self.bot.safe_attachment_filename(r"C:\fakepath\PhD_Cert.pdf", 11),
            "PhD_Cert.pdf",
        )
        self.assertEqual(
            self.bot.safe_attachment_filename("..", 12),
            "attachment-12",
        )
        self.assertEqual(
            self.bot.safe_attachment_filename("bad\x00name\n.pdf", 13),
            "badname.pdf",
        )

    def test_filter_inbound_attachments_by_id_and_filename(self):
        attachments = [
            {"id": 975, "fileName": "PhD.pdf", "contentType": "APPLICATION/PDF", "fileSize": 100},
            {"id": 976, "fileName": "Passport.pdf", "contentType": "APPLICATION/PDF", "fileSize": 200},
        ]
        self.assertEqual(len(self.bot.filter_inbound_attachments(attachments)), 2)
        self.assertEqual(
            [a["id"] for a in self.bot.filter_inbound_attachments(attachments, attachment_ids=[976])],
            [976],
        )
        self.assertEqual(
            [a["id"] for a in self.bot.filter_inbound_attachments(attachments, filenames=["phd.pdf"])],
            [975],
        )
        self.assertEqual(
            self.bot.filter_inbound_attachments(attachments, attachment_ids=[975], filenames=["passport.pdf"]),
            [],
        )

    def test_download_inbound_attachments_writes_files_and_handles_duplicate_names(self):
        client = MagicMock()
        client.list_inbound_attachments.return_value = [
            {
                "id": 975,
                "fileName": "PhD.pdf",
                "contentType": "APPLICATION/PDF",
                "fileSize": 11,
            },
            {
                "id": 976,
                "fileName": "../subdir/PhD.pdf",
                "contentType": "APPLICATION/PDF",
                "fileSize": 15,
            },
        ]
        client.download_inbound_attachment.side_effect = [
            (b"%PDF-1.4 AA", "application/pdf"),
            (b"%PDF-1.4 SECOND", "application/pdf"),
        ]
        with tempfile.TemporaryDirectory() as tmpdir:
            out_dir = pathlib.Path(tmpdir) / "nested" / "peter-1421"
            summary = self.bot.download_inbound_attachments(
                client=client,
                processing_id=1421,
                output_dir=out_dir,
            )
            self.assertEqual(summary["status"], "OK")
            self.assertEqual(summary["processingId"], 1421)
            self.assertEqual(summary["totalAvailable"], 2)
            self.assertEqual(summary["downloadedCount"], 2)
            self.assertEqual(len(summary["attachments"]), 2)

            first, second = summary["attachments"]
            self.assertEqual(first["id"], 975)
            self.assertEqual(first["filename"], "PhD.pdf")
            self.assertEqual(first["savedFilename"], "PhD.pdf")
            self.assertEqual(first["contentType"], "application/pdf")
            self.assertEqual(first["size"], 11)
            self.assertEqual(pathlib.Path(first["localPath"]).read_bytes(), b"%PDF-1.4 AA")

            self.assertEqual(second["id"], 976)
            self.assertEqual(second["savedFilename"], "PhD_976.pdf")
            self.assertEqual(pathlib.Path(second["localPath"]).read_bytes(), b"%PDF-1.4 SECOND")

            client.list_inbound_attachments.assert_called_once_with(1421, source="INBOUND_PROCESSING")

    def test_download_inbound_attachments_handles_empty_attachment_list(self):
        client = MagicMock()
        client.list_inbound_attachments.return_value = []
        with tempfile.TemporaryDirectory() as tmpdir:
            summary = self.bot.download_inbound_attachments(
                client=client,
                processing_id=1421,
                output_dir=pathlib.Path(tmpdir),
            )
            self.assertEqual(summary["status"], "OK")
            self.assertEqual(summary["totalAvailable"], 0)
            self.assertEqual(summary["downloadedCount"], 0)
            self.assertEqual(summary["attachments"], [])
            client.download_inbound_attachment.assert_not_called()

    def test_download_inbound_attachments_filter_mismatch_message(self):
        client = MagicMock()
        client.list_inbound_attachments.return_value = [
            {"id": 975, "fileName": "PhD.pdf", "contentType": "APPLICATION/PDF", "fileSize": 100},
        ]
        with tempfile.TemporaryDirectory() as tmpdir:
            with self.assertRaises(LookupError) as ctx:
                self.bot.download_inbound_attachments(
                    client=client,
                    processing_id=1421,
                    output_dir=pathlib.Path(tmpdir),
                    filenames=["nonexistent.pdf"],
                )
            self.assertIn("PhD.pdf", str(ctx.exception))
            with self.assertRaises(LookupError):
                self.bot.download_inbound_attachments(
                    client=client,
                    processing_id=1421,
                    output_dir=pathlib.Path(tmpdir),
                    attachment_ids=[9999],
                )

    def test_client_download_inbound_attachment_surfaces_material_not_ready_409(self):
        client = self.bot.MailboxApiClient("https://example.test", "u", "p")
        err_payload = json.dumps(
            {
                "code": "MATERIAL_NOT_READY",
                "attachmentId": 975,
                "state": "METADATA_ONLY",
                "message": "Attachment 975 has no local file",
            }
        ).encode("utf-8")
        http_err = urllib.error.HTTPError(
            url="https://example.test/api/mail/mailbox/attachments/975/download",
            code=409,
            msg="Conflict",
            hdrs={},
            fp=io.BytesIO(err_payload),
        )
        client.opener = MagicMock()
        client.opener.open.side_effect = http_err
        with self.assertRaises(self.bot.MaterialNotReadyError) as ctx:
            client.download_inbound_attachment(975)
        self.assertIsInstance(ctx.exception, RuntimeError)
        self.assertEqual(ctx.exception.attachment_id, 975)
        self.assertEqual(ctx.exception.state, "METADATA_ONLY")
        self.assertIn("MATERIAL_NOT_READY", str(ctx.exception))
        self.assertIn("METADATA_ONLY", str(ctx.exception))

    def test_download_inbound_attachments_auto_materializes_and_polls_until_stored(self):
        client = MagicMock()
        client.list_inbound_attachments.return_value = [
            {
                "id": 1012,
                "fileName": "Agreement.pdf",
                "contentType": "application/pdf",
                "fileSize": 16,
            }
        ]
        client.download_inbound_attachment.side_effect = [
            self.bot.MaterialNotReadyError(1012, "METADATA_ONLY", "storage_path is null"),
            (b"%PDF-1.7 CONTENT", "application/pdf"),
        ]
        client.get_mailbox_detail.return_value = {
            "id": 1444,
            "source": "INBOUND_PROCESSING",
            "expertContactId": 8380,
        }
        client.request_material_transfers.return_value = {
            "items": [{"attachmentId": 1012, "transferId": 701, "state": "QUEUED"}],
            "acceptedCount": 1,
            "alreadyReadyCount": 0,
        }
        client.list_expert_materials.side_effect = [
            {"items": [{"attachmentId": 1012, "storageState": "DOWNLOADING"}]},
            {"items": [{"attachmentId": 1012, "storageState": "STORED"}]},
        ]
        fake_clock = [0.0, 0.0, 1.0, 1.0, 2.0]
        with tempfile.TemporaryDirectory() as tmpdir:
            with patch.object(self.bot.time, "sleep") as mock_sleep, patch.object(
                self.bot.time, "monotonic", side_effect=fake_clock
            ):
                summary = self.bot.download_inbound_attachments(
                    client=client,
                    processing_id=1444,
                    output_dir=pathlib.Path(tmpdir),
                    materialize_timeout=30.0,
                    poll_interval=1.0,
                )
            self.assertEqual(summary["status"], "OK")
            self.assertEqual(summary["downloadedCount"], 1)
            self.assertEqual(summary["materializedCount"], 1)
            att = summary["attachments"][0]
            self.assertEqual(att["id"], 1012)
            self.assertTrue(att["materialized"])
            self.assertEqual(pathlib.Path(att["localPath"]).read_bytes(), b"%PDF-1.7 CONTENT")
            client.get_mailbox_detail.assert_called_once_with(1444, source="INBOUND_PROCESSING")
            client.request_material_transfers.assert_called_once_with(8380, [1012])
            self.assertEqual(client.list_expert_materials.call_count, 2)
            self.assertEqual(mock_sleep.call_count, 2)

    def test_download_inbound_attachments_mixed_batch_preserves_order_and_uses_explicit_contact_id(self):
        client = MagicMock()
        client.list_inbound_attachments.return_value = [
            {"id": 1012, "fileName": "First.pdf", "contentType": "application/pdf", "fileSize": 5},
            {"id": 1013, "fileName": "Second.pdf", "contentType": "application/pdf", "fileSize": 6},
        ]
        client.download_inbound_attachment.side_effect = [
            self.bot.MaterialNotReadyError(1012, "METADATA_ONLY", "not ready"),
            (b"READY!", "application/pdf"),
            (b"FETCH", "application/pdf"),
        ]
        client.request_material_transfers.return_value = {
            "items": [{"attachmentId": 1012, "transferId": 801, "state": "STORED"}],
            "acceptedCount": 0,
            "alreadyReadyCount": 1,
        }
        with tempfile.TemporaryDirectory() as tmpdir:
            with patch.object(self.bot.time, "sleep") as mock_sleep:
                summary = self.bot.download_inbound_attachments(
                    client=client,
                    processing_id=1444,
                    output_dir=pathlib.Path(tmpdir),
                    contact_id=8380,
                )
            self.assertEqual([a["id"] for a in summary["attachments"]], [1012, 1013])
            self.assertEqual([a["materialized"] for a in summary["attachments"]], [True, False])
            self.assertEqual(summary["materializedCount"], 1)
            client.get_mailbox_detail.assert_not_called()
            client.request_material_transfers.assert_called_once_with(8380, [1012])
            mock_sleep.assert_not_called()

    def test_download_inbound_attachments_no_materialize_fails_fast(self):
        client = MagicMock()
        client.list_inbound_attachments.return_value = [
            {"id": 1012, "fileName": "Agreement.pdf", "contentType": "application/pdf", "fileSize": 10}
        ]
        client.download_inbound_attachment.side_effect = self.bot.MaterialNotReadyError(
            1012, "METADATA_ONLY", "storage_path is null"
        )
        with tempfile.TemporaryDirectory() as tmpdir:
            with self.assertRaises(self.bot.MaterialNotReadyError):
                self.bot.download_inbound_attachments(
                    client=client,
                    processing_id=1444,
                    output_dir=pathlib.Path(tmpdir),
                    auto_materialize=False,
                )
        client.get_mailbox_detail.assert_not_called()
        client.request_material_transfers.assert_not_called()

    def test_download_inbound_attachments_fails_fast_on_terminal_transfer_failure(self):
        client = MagicMock()
        client.list_inbound_attachments.return_value = [
            {"id": 1012, "fileName": "Agreement.pdf", "contentType": "application/pdf", "fileSize": 10}
        ]
        client.download_inbound_attachment.side_effect = self.bot.MaterialNotReadyError(
            1012, "METADATA_ONLY", "storage_path is null"
        )
        client.request_material_transfers.return_value = {
            "items": [{"attachmentId": 1012, "transferId": 701, "state": "QUEUED"}],
            "acceptedCount": 1,
            "alreadyReadyCount": 0,
        }
        client.list_expert_materials.return_value = {
            "items": [
                {
                    "attachmentId": 1012,
                    "storageState": "FAILED",
                    "error": {"code": "IMAP_FETCH_FAILED", "message": "UID expired"},
                }
            ]
        }
        with tempfile.TemporaryDirectory() as tmpdir:
            with patch.object(self.bot.time, "sleep"):
                with self.assertRaises(RuntimeError) as ctx:
                    self.bot.download_inbound_attachments(
                        client=client,
                        processing_id=1444,
                        output_dir=pathlib.Path(tmpdir),
                        contact_id=8380,
                        materialize_timeout=30.0,
                        poll_interval=0.5,
                    )
        self.assertIn("FAILED", str(ctx.exception))
        self.assertIn("IMAP_FETCH_FAILED", str(ctx.exception))

    def test_download_inbound_attachments_fails_fast_on_no_reliable_source(self):
        client = MagicMock()
        client.list_inbound_attachments.return_value = [
            {"id": 1012, "fileName": "Old.pdf", "contentType": "application/pdf", "fileSize": 10}
        ]
        client.download_inbound_attachment.side_effect = [
            self.bot.MaterialNotReadyError(1012, "SOURCE_UNAVAILABLE", "no local file"),
            self.bot.MaterialNotReadyError(1012, "SOURCE_UNAVAILABLE", "no local file"),
        ]
        client.request_material_transfers.return_value = {
            "items": [{"attachmentId": 1012, "transferId": None, "state": None}],
            "acceptedCount": 0,
            "alreadyReadyCount": 0,
        }
        with tempfile.TemporaryDirectory() as tmpdir:
            with self.assertRaises(RuntimeError) as ctx:
                self.bot.download_inbound_attachments(
                    client=client,
                    processing_id=1444,
                    output_dir=pathlib.Path(tmpdir),
                    contact_id=8380,
                )
        self.assertIn("无可用远端来源", str(ctx.exception))

    def test_download_inbound_attachments_times_out_when_transfer_stays_queued(self):
        client = MagicMock()
        client.list_inbound_attachments.return_value = [
            {"id": 1012, "fileName": "Agreement.pdf", "contentType": "application/pdf", "fileSize": 10}
        ]
        client.download_inbound_attachment.side_effect = self.bot.MaterialNotReadyError(
            1012, "METADATA_ONLY", "storage_path is null"
        )
        client.request_material_transfers.return_value = {
            "items": [{"attachmentId": 1012, "transferId": 701, "state": "QUEUED"}],
            "acceptedCount": 1,
            "alreadyReadyCount": 0,
        }
        client.list_expert_materials.return_value = {
            "items": [{"attachmentId": 1012, "storageState": "QUEUED"}]
        }
        fake_clock = [100.0, 100.0, 105.0]
        with tempfile.TemporaryDirectory() as tmpdir:
            with patch.object(self.bot.time, "sleep"), patch.object(
                self.bot.time, "monotonic", side_effect=fake_clock
            ):
                with self.assertRaises(RuntimeError) as ctx:
                    self.bot.download_inbound_attachments(
                        client=client,
                        processing_id=1444,
                        output_dir=pathlib.Path(tmpdir),
                        contact_id=8380,
                        materialize_timeout=5.0,
                        poll_interval=1.0,
                    )
        self.assertIn("超时", str(ctx.exception))
        self.assertIn("QUEUED", str(ctx.exception))

    def test_download_inbound_attachments_falls_back_to_direct_probe_if_missing_from_materials(self):
        client = MagicMock()
        client.list_inbound_attachments.return_value = [
            {"id": 1012, "fileName": "Agreement.pdf", "contentType": "application/pdf", "fileSize": 7}
        ]
        client.download_inbound_attachment.side_effect = [
            self.bot.MaterialNotReadyError(1012, "METADATA_ONLY", "not ready"),
            self.bot.MaterialNotReadyError(1012, "DOWNLOADING", "downloading"),
            (b"%PDF-OK", "application/pdf"),
        ]
        client.request_material_transfers.return_value = {
            "items": [{"attachmentId": 1012, "transferId": 701, "state": "QUEUED"}],
            "acceptedCount": 1,
            "alreadyReadyCount": 0,
        }
        client.list_expert_materials.return_value = {"items": []}
        fake_clock = [0.0, 0.0, 1.0, 1.0, 2.0]
        with tempfile.TemporaryDirectory() as tmpdir:
            with patch.object(self.bot.time, "sleep"), patch.object(
                self.bot.time, "monotonic", side_effect=fake_clock
            ):
                summary = self.bot.download_inbound_attachments(
                    client=client,
                    processing_id=1444,
                    output_dir=pathlib.Path(tmpdir),
                    contact_id=8380,
                    materialize_timeout=10.0,
                    poll_interval=1.0,
                )
            self.assertEqual(summary["downloadedCount"], 1)
            self.assertEqual(summary["materializedCount"], 1)

    def test_download_inbound_attachments_errors_when_contact_id_unresolvable(self):
        client = MagicMock()
        client.list_inbound_attachments.return_value = [
            {"id": 1012, "fileName": "Agreement.pdf", "contentType": "application/pdf", "fileSize": 10}
        ]
        client.download_inbound_attachment.side_effect = self.bot.MaterialNotReadyError(
            1012, "METADATA_ONLY", "not ready"
        )
        client.get_mailbox_detail.return_value = {"id": 1444, "expertContactId": None}
        with tempfile.TemporaryDirectory() as tmpdir:
            with self.assertRaises(RuntimeError) as ctx:
                self.bot.download_inbound_attachments(
                    client=client,
                    processing_id=1444,
                    output_dir=pathlib.Path(tmpdir),
                )
        self.assertIn("expertContactId", str(ctx.exception))

    def test_client_materialization_api_paths_and_payloads(self):
        client = self.bot.MailboxApiClient("https://example.test", "u", "p")
        with patch.object(client, "request_json") as mock_req:
            mock_req.return_value = {"id": 1444, "expertContactId": 8380}
            detail = client.get_mailbox_detail(1444, source="INBOUND_PROCESSING")
            self.assertEqual(detail["expertContactId"], 8380)
            mock_req.assert_called_once_with("GET", "/api/mail/mailbox/INBOUND_PROCESSING/1444")

        with patch.object(client, "request_json") as mock_req:
            mock_req.return_value = {"items": [], "acceptedCount": 1, "alreadyReadyCount": 0}
            client.request_material_transfers(8380, [1012, 1012, 1013])
            mock_req.assert_called_once_with(
                "POST",
                "/api/expert-contacts/8380/materials/transfers",
                {"attachmentIds": [1012, 1013]},
            )

        with patch.object(client, "request_json") as mock_req:
            mock_req.return_value = {"items": []}
            client.list_expert_materials(8380, source="INBOUND_PROCESSING", source_id=1444, page=0, size=50)
            mock_req.assert_called_once_with(
                "GET",
                "/api/expert-contacts/8380/materials?page=0&size=50&source=INBOUND_PROCESSING&sourceId=1444",
            )

    def test_parser_download_attachments_materialization_options(self):
        parser = self.bot.build_parser()
        args = parser.parse_args(
            [
                "download-attachments",
                "--processing-id",
                "1444",
                "--output-dir",
                "/tmp/out",
                "--contact-id",
                "8380",
                "--no-materialize",
                "--materialize-timeout",
                "45",
                "--poll-interval",
                "0.5",
            ]
        )
        self.assertEqual(args.contact_id, 8380)
        self.assertTrue(args.no_materialize)
        self.assertEqual(args.materialize_timeout, 45.0)
        self.assertEqual(args.poll_interval, 0.5)

    def test_parser_accepts_env_file_before_or_after_subcommand(self):
        parser = self.bot.build_parser()
        args_before = parser.parse_args(
            [
                "--env-file",
                "/tmp/a.env",
                "download-attachments",
                "--processing-id",
                "1421",
                "--output-dir",
                "/tmp/out",
            ]
        )
        self.assertEqual(args_before.env_file, "/tmp/a.env")
        self.assertEqual(args_before.processing_id, 1421)

        args_after = parser.parse_args(
            [
                "download-attachments",
                "--processing-id",
                "1421",
                "--output-dir",
                "/tmp/out",
                "--attachment-id",
                "975",
                "--filename",
                "PhD.pdf",
                "--env-file",
                "/tmp/b.env",
            ]
        )
        self.assertEqual(args_after.env_file, "/tmp/b.env")
        self.assertEqual(args_after.attachment_id, [975])
        self.assertEqual(args_after.filename, ["PhD.pdf"])

    def test_cmd_fetch_thread_enriches_inbound_attachments_with_backward_compat(self):
        mock_client = MagicMock()
        mock_client.request_json.side_effect = [
            {
                "items": [
                    {
                        "contactId": 8380,
                        "name": "Peter Friedman",
                        "email": "peter@isensors.net",
                        "emails": ["peter@isensors.net"],
                        "latestInbound": {"processingId": 1421, "accountCode": "LiLei_QF"},
                    }
                ]
            },
            {
                "items": [
                    {
                        "id": 9949,
                        "source": "MAIL_RECORD",
                        "direction": "OUTBOUND",
                        "accountCode": "LiLei_QF",
                        "eventAt": "2026-10-10T19:13:58",
                        "subject": "Hello",
                        "attachmentCount": 0,
                        "firstAttachmentNames": [],
                        "outboundAttachments": [],
                        "body": "Hi",
                    },
                    {
                        "id": 1421,
                        "source": "INBOUND_PROCESSING",
                        "direction": "INBOUND",
                        "accountCode": "LiLei_QF",
                        "eventAt": "2026-12-21T06:16:35",
                        "subject": "Docs",
                        "attachmentCount": 2,
                        "firstAttachmentNames": ["PhD.pdf", "Passport.pdf"],
                        "outboundAttachments": [],
                        "cleanedBody": "Attached.",
                    },
                ]
            },
            {"id": None, "version": 0, "state": None, "content": None},
            {"configured": True, "countryCode": "RS", "countryLabel": "塞尔维亚", "effectiveZoneId": "Europe/Belgrade", "zoneLabel": "塞尔维亚 · 贝尔格莱德"},
        ]
        mock_client.list_inbound_attachments.return_value = [
            {"id": 975, "fileName": "PhD.pdf", "contentType": "APPLICATION/PDF", "fileSize": 23628},
            {"id": 976, "fileName": "Passport.pdf", "contentType": "APPLICATION/PDF", "fileSize": 192455},
        ]
        parser = self.bot.build_parser()
        args = parser.parse_args(["fetch-thread", "--query", "Peter Friedman"])
        buf = io.StringIO()
        with patch.object(self.bot, "_require_client", return_value=mock_client):
            with redirect_stdout(buf):
                self.bot.cmd_fetch_thread(args)
        output = json.loads(buf.getvalue())
        self.assertTrue(output["nowBeijing"])
        self.assertEqual(output["expertLocation"]["zoneId"], "Europe/Belgrade")
        self.assertIsNone(output["draftRecommendedSendTime"])
        self.assertEqual(len(output["messages"]), 2)
        outbound_msg, inbound_msg = output["messages"]
        self.assertEqual(outbound_msg["inboundAttachments"], [])
        self.assertEqual(inbound_msg["inboundAttachmentNames"], ["PhD.pdf", "Passport.pdf"])
        self.assertEqual(
            inbound_msg["inboundAttachments"],
            [
                {"id": 975, "filename": "PhD.pdf", "contentType": "application/pdf", "size": 23628},
                {"id": 976, "filename": "Passport.pdf", "contentType": "application/pdf", "size": 192455},
            ],
        )
        mock_client.list_inbound_attachments.assert_called_once_with(1421, source="INBOUND_PROCESSING")

    def test_build_save_payload_sets_preserves_and_clears_recommended_send_time(self):
        created = self.bot.build_save_payload(
            current_detail={"version": 0, "state": None, "expertEmail": "a@example.org"},
            subject="Re: Hello",
            plain_text="Hello there.",
            recommended_send_time={
                "beijingTime": "12-28（周一）16:00",
                "localTime": "12-28（周一）09:00（贝尔格莱德）",
                "reason": "避开圣诞假期",
            },
        )
        self.assertEqual(
            created["content"]["context"]["recommendedSendTime"],
            {
                "beijingTime": "12-28（周一）16:00",
                "localTime": "12-28（周一）09:00（贝尔格莱德）",
                "reason": "避开圣诞假期",
            },
        )
        preserved = self.bot.build_save_payload(
            current_detail={"version": 1, "state": "ACTIVE", "content": created["content"]},
            subject="Re: Hello",
            plain_text="Updated body.",
        )
        self.assertEqual(
            preserved["content"]["context"]["recommendedSendTime"],
            created["content"]["context"]["recommendedSendTime"],
        )
        cleared = self.bot.build_save_payload(
            current_detail={"version": 2, "state": "ACTIVE", "content": created["content"]},
            subject="Re: Hello",
            plain_text="Updated body.",
            clear_recommended_send_time=True,
        )
        self.assertIsNone(cleared["content"]["context"]["recommendedSendTime"])

    def test_list_pending_parser_defaults_to_limit_10_and_precheck_exit_codes(self) -> None:
        parser = self.bot.build_parser()
        args = parser.parse_args(["list-pending"])
        self.assertEqual(args.limit, 10)
        self.assertFalse(args.include_processed)
        self.assertFalse(args.has_any)

        calls = []

        class FakeClient:
            def request_json(self, method, path, body=None):
                calls.append((method, path, body))
                return {"batchLimit": 10, "unprocessedTotal": 3, "returnedCount": 3, "items": [{"contactId": 42}]}

        resp = self.bot.fetch_pending_for_triage(FakeClient(), limit=10, unprocessed_only=True)
        self.assertEqual(calls[0], ("GET", "/api/mail/mailbox/ai-triage/pending?limit=10&unprocessedOnly=true", None))
        self.assertEqual(self.bot.precheck_exit_code(resp), 0)
        self.assertEqual(self.bot.precheck_exit_code({"unprocessedTotal": 0, "items": []}), 1)

    def test_build_ai_triage_payload_supports_qualified_draft_and_unsuitable_no_draft(self) -> None:
        qualified = self.bot.build_ai_triage_payload(
            processing_id=1501,
            add_tags=["法国", "纳米材料", "法国"],
            mark_following=True,
            country_code="fr",
            zone_id="Europe/Paris",
            subject="Re: Collaboration",
            body_text="Dear Prof. Test,\n\nPlease see Qiming_Program_Information.pdf.",
            attach_qiming=True,
            recommended_send_beijing="12-28（周一）16:00",
            recommended_send_local="12-28（周一）09:00（巴黎）",
            recommended_send_reason="工作日早晨",
            verdict="QUALIFIED",
            qualification_summary="法国里尔大学正教授，满足申报要求",
            profile_evidence_text="https://univ-lille.fr/profile",
            inbound_intent_summary="态度积极，询问项目详情",
            unconfirmed_gaps=["经费拨付方式"],
            reply_chinese_translation="尊敬的 Test 教授……",
            reply_strategy_note="首回附启明 PDF",
        )
        self.assertEqual(qualified["processingId"], 1501)
        self.assertEqual(qualified["addTags"], ["法国", "纳米材料"])
        self.assertTrue(qualified["markFollowing"])
        self.assertEqual(qualified["location"], {"countryCode": "FR", "zoneId": "Europe/Paris"})
        self.assertEqual(qualified["draft"]["attachQiming"], True)
        self.assertEqual(qualified["draft"]["recommendedSendTime"]["beijingTime"], "12-28（周一）16:00")
        self.assertEqual(qualified["aiReport"]["qualificationVerdict"], "QUALIFIED")
        self.assertEqual(qualified["aiReport"]["unconfirmedGaps"], ["经费拨付方式"])

        unsuitable = self.bot.build_ai_triage_payload(
            processing_id=1602,
            add_tags=["智利", "应用数学", "专业不合适"],
            mark_following=False,
            verdict="UNSUITABLE_MAJOR",
            qualification_summary="纯数学方向，无工业产线应用",
            inbound_intent_summary="询问具体合作高校",
        )
        self.assertIsNone(unsuitable["draft"])
        self.assertFalse(unsuitable["markFollowing"])
        self.assertEqual(unsuitable["aiReport"]["qualificationVerdict"], "UNSUITABLE_MAJOR")

    def test_apply_ai_triage_forwards_profile_snapshot_from_cli_and_file(self) -> None:
        direct = self.bot.build_ai_triage_payload(
            processing_id=1701,
            add_tags=["美国", "人工智能"],
            mark_following=True,
            verdict="QUALIFIED",
            qualification_summary="美国华人专家",
            inbound_intent_summary="愿意进一步沟通",
            profile_snapshot={
                "sourceCountry": "美国",
                "professionalTitle": "Full Professor",
                "researchAbility": "STRONG",
                "overseasChinese": True,
            },
        )
        self.assertEqual(
            direct["profileSnapshot"],
            {
                "sourceCountry": "美国",
                "professionalTitle": "Full Professor",
                "researchAbility": "STRONG",
                "overseasChinese": True,
            },
        )

        with tempfile.TemporaryDirectory() as tmpdir:
            snap_path = pathlib.Path(tmpdir) / "snap.json"
            snap_path.write_text(
                json.dumps({"industry": "半导体", "nationality": "美国", "chinaConnections": "中科大本科"}, ensure_ascii=False),
                encoding="utf-8",
            )
            parser = self.bot.build_parser()
            args = parser.parse_args(
                [
                    "apply-ai-triage",
                    "--contact-id",
                    "77",
                    "--processing-id",
                    "1702",
                    "--verdict",
                    "QUALIFIED",
                    "--qualification-summary",
                    "符合要求",
                    "--inbound-intent-summary",
                    "愿沟通",
                    "--profile-snapshot-file",
                    str(snap_path),
                    "--professional-title",
                    "Associate Professor",
                    "--research-ability",
                    "ABOVE_AVERAGE",
                    "--overseas-chinese",
                ]
            )
            captured = {}

            class FakeClient:
                def request_json(self, method, path, body=None):
                    captured["method"] = method
                    captured["path"] = path
                    captured["body"] = body
                    return {"id": 1}

            buf = io.StringIO()
            with patch.object(self.bot, "_require_client", return_value=FakeClient()):
                with redirect_stdout(buf):
                    self.bot.cmd_apply_ai_triage(args)

            self.assertEqual(captured["method"], "POST")
            self.assertEqual(captured["path"], "/api/mail/mailbox/conversations/77/ai-triage")
            self.assertEqual(
                captured["body"]["profileSnapshot"],
                {
                    "industry": "半导体",
                    "nationality": "美国",
                    "chinaConnections": "中科大本科",
                    "professionalTitle": "Associate Professor",
                    "researchAbility": "ABOVE_AVERAGE",
                    "overseasChinese": True,
                },
            )


if __name__ == "__main__":
    unittest.main()
