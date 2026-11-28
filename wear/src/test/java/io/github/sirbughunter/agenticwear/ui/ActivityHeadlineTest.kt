package io.github.sirbughunter.agenticwear.ui
import io.github.sirbughunter.agenticwear.data.PayloadCodec
import io.github.sirbughunter.agenticwear.model.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class ActivityHeadlineTest {
    @Test fun `only bounded known headlines are accepted`() {
        assertEquals(ActivityHeadline(ActivityIcon.SEARCH,"Searching files"), PayloadCodec.decodeActivityHeadline(JSONObject("""{"icon":"search","title":"Searching files","body":"never display"}""")))
        assertNull(PayloadCodec.decodeActivityHeadline(JSONObject("""{"icon":"unknown","title":"Title"}""")))
        assertNull(PayloadCodec.decodeActivityHeadline(JSONObject().put("icon","web").put("title","x".repeat(97))))
    }
    @Test fun `old snapshots cannot roll back headlines and terminal updates clear them`() {
        val current=ChatSnapshot("chat","Chat",SessionStatus.ACTIVE,emptyList(),20,activityHeadline=ActivityHeadline(ActivityIcon.WEB,"Web search"))
        assertEquals(current.activityHeadline, mergeChatSnapshot(current,current.copy(generatedAtMillis=10,activityHeadline=null)).activityHeadline)
        val stopped=current.copy(generatedAtMillis=30,status=SessionStatus.IDLE,activityHeadline=null)
        assertNull(mergeChatSnapshot(current,stopped).activityHeadline)
    }
    @Test fun `live headlines survive the repository persistence path`() {
        val current=ChatSnapshot("chat","Chat",SessionStatus.ACTIVE,emptyList(),20,activityHeadline=ActivityHeadline(ActivityIcon.WEB,"Web search"))
        assertEquals(current.activityHeadline, PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(current))!!.activityHeadline)
    }
    @Test fun `wire headline survives save reload and terminal snapshot removes it`() {
        val payload=JSONObject("""{"version":1,"kind":"chat.snapshot","threadId":"chat","title":"Chat","status":"active","messages":[],"generatedAt":20,"activityHeadline":{"icon":"terminal","title":"Running a command"}}""")
        val received=PayloadCodec.decodeChatSnapshot(payload)!!
        val displayed=PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(received))!!
        assertEquals(ActivityHeadline(ActivityIcon.TERMINAL,"Running a command"), displayed.activityHeadline)
        val finished=PayloadCodec.decodeChatSnapshot(payload.put("status","idle").put("generatedAt",30))!!
        val merged=mergeChatSnapshot(displayed,finished)
        assertNull(PayloadCodec.chatSnapshotFromJson(PayloadCodec.chatSnapshotToJson(merged))!!.activityHeadline)
    }
}
