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

    @Test
    fun calendarAttachmentMentionRequiresCalendarAndCountsTowardMinimum() {
        Mockito.doReturn(listOf(BuiltinAttachmentOption("qiming-program-information-v1",pdf,"application/pdf",10)))
            .`when`(builtins).list(42)
        val calBody = "I have attached the calendar invitation for our Zoom meeting."
        val calContent = MailReplyDraftContent(text=calBody)
        val withoutCal = service.plan(42,calContent,false,null)
        assertTrue(withoutCal.requiresCalendar)
        assertTrue(withoutCal.warning.contains("日历"))
        assertThrows(AttachmentProblem::class.java) {
            service.apply(42,MailReplyDraftSaveRequest(1,calContent),withoutCal,emptyList(),null)
        }
        val satisfiedOnReview = service.apply(42,MailReplyDraftSaveRequest(1,calContent),withoutCal,emptyList(),"meeting-2026-12-28-abc123.ics")
        assertEquals(calContent,satisfiedOnReview.content)

        val withCal = service.plan(42,calContent,false,"meeting-2026-12-28-abc123.ics")
        assertEquals(listOf("meeting-2026-12-28-abc123.ics"),withCal.names)
        assertTrue(withCal.warning.isEmpty())

        val combined = MailReplyDraftContent(text="I have attached both $pdf and the calendar invite.")
        assertTrue(service.plan(42,combined,true,null).warning.contains("日历"))
        val combinedReady = service.plan(42,combined,true,"meeting-2026-12-28-abc123.ics")
        assertEquals(listOf(pdf,"meeting-2026-12-28-abc123.ics"),combinedReady.names)
        assertTrue(combinedReady.warning.isEmpty())

        val historical = MailReplyDraftContent(text="Did you receive the previously attached calendar invite?")
        assertTrue(service.plan(42,historical,false,null).warning.isEmpty())
        Mockito.verifyNoInteractions(outbound)
    }
}
