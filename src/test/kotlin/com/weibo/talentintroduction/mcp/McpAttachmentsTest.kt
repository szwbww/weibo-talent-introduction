package com.weibo.talentintroduction.mcp

import com.weibo.talentintroduction.mail.service.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.mock.web.MockMultipartFile

class McpAttachmentsTest {
    private val outbound = Mockito.mock(OutboundAttachmentService::class.java)
    private val builtins = Mockito.mock(BuiltinAttachmentService::class.java)
    private val service = McpAttachments(builtins,outbound)
    private val pdf = "Qiming_Program_Information.pdf"

    @Test
    fun attachmentIntentAndHistoricalMentions() {
        Mockito.doReturn(listOf(BuiltinAttachmentOption("qiming-program-information-v1",pdf,"application/pdf",10)))
            .`when`(builtins).list(42)
        fun plan(text: String, flag: Boolean? = null) = service.plan(42,MailReplyDraftContent(text=text),flag)
        assertEquals(listOf(pdf),plan("I have attached our updated program overview for your review.").names)
        assertEquals(listOf(pdf),plan("For more details, please refer to the attached $pdf.").names)
        assertEquals(listOf(pdf),plan("Please review the materials.",true).names)
        assertTrue(plan("Did you receive the previously attached $pdf?").names.isEmpty())
        assertTrue(plan("We can discuss the program overview via Zoom.").names.isEmpty())
        assertTrue(plan("Thank you for your attached CV.").warning.isEmpty())
        assertTrue(plan("Please see the attached program overview.",false).names.isEmpty())
        Mockito.verifyNoInteractions(outbound)
    }

    @Test
    fun rejectMissingDuplicateAndUnavailableFilesBeforeWriting() {
        val content = MailReplyDraftContent(text="Please see the attached files.")
        val request = MailReplyDraftSaveRequest(1,content)
        val plan = service.plan(42,content,null)
        val file = MockMultipartFile("files","intro.pdf","application/pdf",byteArrayOf(1))
        assertThrows(AttachmentProblem::class.java) { service.apply(42,request,plan,emptyList()) }
        assertThrows(AttachmentProblem::class.java) { service.apply(42,request,plan,listOf(file,file)) }
        val failed = MailReplyDraftAttachments(items=listOf(MailReplyDraftAttachmentItem("a","failed")))
        assertThrows(AttachmentProblem::class.java) {
            service.plan(42,content.copy(context=MailReplyDraftContext(outboundAttachmentDraft=failed)),null)
        }
        Mockito.verifyNoInteractions(outbound,builtins)
    }
}
