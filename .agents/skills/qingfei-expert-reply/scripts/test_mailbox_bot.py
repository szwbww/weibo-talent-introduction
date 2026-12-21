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
        with self.assertRaises(RuntimeError) as ctx:
            client.download_inbound_attachment(975)
        self.assertIn("MATERIAL_NOT_READY", str(ctx.exception))
        self.assertIn("METADATA_ONLY", str(ctx.exception))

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


if __name__ == "__main__":
    unittest.main()
