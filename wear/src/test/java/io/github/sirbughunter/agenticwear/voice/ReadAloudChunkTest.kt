package io.github.sirbughunter.agenticwear.voice

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReadAloudChunkTest {
    private fun packet() = JSONObject().put("version",1).put("kind","readAloud.chunk").put("streamId","s")
        .put("sequence",0).put("sampleRate",24000).put("done",false).put("audioBase64","AQIDBA==")
    private fun rejects(packet: JSONObject, stream: String = "s", sequence: Int = 0) {
        assertTrue(runCatching { decodeReadAloudChunk(packet,stream,sequence) }.isFailure)
    }
    @Test fun preservesExactPcmAndRequiresEmptyEndMarker() {
        assertArrayEquals(byteArrayOf(1,2,3,4),decodeReadAloudChunk(packet(),"s",0).pcm)
        assertTrue(decodeReadAloudChunk(packet().put("done",true).put("audioBase64",""),"s",0).done)
        rejects(packet().put("done",true));rejects(packet().put("audioBase64",""))
    }
    @Test fun rejectsWrongSessionSequenceFormatOrFailure() {
        rejects(packet(),"old");rejects(packet(),sequence=1);rejects(packet().put("sampleRate",44100))
        rejects(packet().put("version",2));rejects(packet().put("kind","readAloud.error"));rejects(packet().put("done","true"))
    }
    @Test fun rejectsMalformedOddAndOversizedPcm() {
        rejects(packet().put("audioBase64","?invalid"));rejects(packet().put("audioBase64","AQ=="))
        rejects(packet().put("audioBase64","AAAA".repeat(64001)))
    }
}
