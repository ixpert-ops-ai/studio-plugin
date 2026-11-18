package net.ib.ixpert.ops.wuwagent.action

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-87 (다)-1c: 결과 송신 순서. IDE 없이 EDT 큐(invokeLater)와 브릿지 송신 방식을 흉내 낸다.
 *  - sendMessage: 큐 없이 즉시 웹뷰에 도착(JcefBridge.kt:54), sendMessageChunk: invokeLater 1홉(JcefBridge.kt:71-72)
 *  - 도착 순서는 log에 기록한다.
 */
class ResultMessageSenderTest {

    private class Edt {
        private val queue = ArrayDeque<() -> Unit>()
        fun invokeLater(task: () -> Unit) { queue.addLast(task) }
        fun runAll() { while (queue.isNotEmpty()) queue.removeFirst()() }
    }

    private class FakeBridge(private val edt: Edt, val log: MutableList<String>) : ResultSink {
        override fun sendMessage(subType: String, content: String, messageId: String?) { log.add("msg:$subType") }
        override fun sendMessageChunk(messageId: String, content: String) { edt.invokeLater { log.add("chunk:$content") } }
    }

    private fun world(): Triple<Edt, FakeBridge, ResultMessageSender> {
        val edt = Edt(); val log = mutableListOf<String>()
        val bridge = FakeBridge(edt, log)
        return Triple(edt, bridge, ResultMessageSender(bridge) { task -> edt.invokeLater(task) })
    }

    // 1) 고치기 전 코드의 모양(결과 블록 안에서 청크 다음에 chat을 바로 보냄)을 그대로 흉내 내면 chat이 청크보다 먼저 도착한다(역전 재현)
    @Test
    fun t1_oldShapeReproducesTheInversion() {
        val (edt, bridge, _) = world()
        edt.invokeLater {
            bridge.sendMessageChunk("m", "extra")
            bridge.sendMessage("chat", "", "m")
            bridge.sendMessage("analyze_removed", "{}", "m")
        }
        edt.runAll()
        assertEquals(listOf("msg:chat", "msg:analyze_removed", "chunk:extra"), bridge.log)
    }

    // 2) 정상 경로: 추가 본문 청크 → chat → analyze_removed 순서로 도착한다. 청크가 없으면 chat → analyze_removed, 목록이 없으면 chat만.
    @Test
    fun t2_resultPathKeepsChunkThenChatThenRemoved() {
        val (edt, bridge, sender) = world()
        edt.invokeLater { sender.finishResult("m", "extra", "{\"candidates\":[]}") }
        edt.runAll()
        assertEquals(listOf("chunk:extra", "msg:chat", "msg:analyze_removed"), bridge.log)

        val (edt2, bridge2, sender2) = world()
        edt2.invokeLater { sender2.finishResult("m", null, "{}") }
        edt2.runAll()
        assertEquals(listOf("msg:chat", "msg:analyze_removed"), bridge2.log)

        val (edt3, bridge3, sender3) = world()
        edt3.invokeLater { sender3.finishResult("m", "extra", null) }
        edt3.runAll()
        assertEquals(listOf("chunk:extra", "msg:chat"), bridge3.log)
    }

    // 3) incomplete 경로: chat → analyze_incomplete(원래 순서). 앞선 청크가 큐에 있어도 그 뒤에 도착한다.
    @Test
    fun t3_incompletePathKeepsChatThenIncomplete() {
        val (edt, bridge, sender) = world()
        edt.invokeLater { bridge.sendMessageChunk("m", "pipe-last") }
        edt.invokeLater { sender.finishIncomplete("m", "{\"requirement\":\"r\"}") }
        edt.runAll()
        assertEquals(listOf("chunk:pipe-last", "msg:chat", "msg:analyze_incomplete"), bridge.log)
    }

    // 4) 파이프라인 청크는 라우터가 invokeLater로 한 번 더 감싸 2홉이다(바깥 invokeLater + sendMessageChunk의 invokeLater).
    //    결과 블록이 바로 뒤에 큐에 들어와도 마지막 청크가 chat보다 먼저 도착한다. 같은 흐름을 옛 방식(chat 즉시)으로 보내면 chat이 먼저다.
    @Test
    fun t4_twoHopPipelineChunkArrivesBeforeChat() {
        val (edt, bridge, sender) = world()
        edt.invokeLater { bridge.sendMessageChunk("m", "pipe-last") }      // onChunk: invokeLater { sendMessageChunk } (2홉)
        edt.invokeLater { sender.finishResult("m", null, null) }           // 결과 블록(큐에 바로 뒤따라 들어옴)
        edt.runAll()
        assertEquals(listOf("chunk:pipe-last", "msg:chat"), bridge.log)

        val (edtOld, bridgeOld, _) = world()
        edtOld.invokeLater { bridgeOld.sendMessageChunk("m", "pipe-last") }
        edtOld.invokeLater { bridgeOld.sendMessage("chat", "", "m") }      // 옛 방식: 즉시 실행
        edtOld.runAll()
        assertEquals(listOf("msg:chat", "chunk:pipe-last"), bridgeOld.log)
    }

    // 5) /implement 블록과 분석 결과 블록이 같은 함수를 쓴다(라우터에 청크 뒤 즉시 chat을 보내는 옛 모양이 남아 있지 않다)
    @Test
    fun t5_routerUsesTheSameSenderInBothBlocks() {
        val router = File("src/main/kotlin/net/ib/ixpert/ops/wuwagent/action/WebviewActionRouter.kt").readText(Charsets.UTF_8)
        assertTrue(router.contains("resultSender.finishResult(messageId, resultExtraText,"))
        assertTrue(router.contains("resultSender.finishIncomplete("))
        assertTrue(router.contains("ResultMessageSender(BridgeResultSink(bridge)).finishImplement(messageId, extraText)"))
        assertFalse("옛 모양: 안내 청크를 큐에 넣고 chat을 즉시 보내던 결과 블록", router.contains("bridge.sendMessageChunk(messageId, extraText)"))
        assertFalse("옛 모양: 스트리밍 종료 신호를 즉시 보내던 줄", router.contains("bridge.sendMessage(\"chat\", \"\", messageId) // 스트리밍 종료 신호"))
    }
}
