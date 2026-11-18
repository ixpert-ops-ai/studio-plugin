package net.ib.ixpert.ops.wuwagent.action

import com.intellij.openapi.application.ApplicationManager
import net.ib.ixpert.ops.wuwagent.ui.bridge.JcefBridge

/** 결과 송신이 쓰는 웹뷰 송신기. 시험에서는 가짜로 바꿔 끼운다. */
internal interface ResultSink {
    fun sendMessage(subType: String, content: String, messageId: String?)
    fun sendMessageChunk(messageId: String, content: String)
}

/** 실제 브릿지로 보내는 송신기. */
internal class BridgeResultSink(private val bridge: JcefBridge) : ResultSink {
    override fun sendMessage(subType: String, content: String, messageId: String?) = bridge.sendMessage(subType, content, messageId)
    override fun sendMessageChunk(messageId: String, content: String) = bridge.sendMessageChunk(messageId, content)
}

/**
 * 결과(스트리밍 청크 뒤의 마무리 메시지) 송신 순서를 지킨다(B-87 다-1c).
 *
 * 문제: [JcefBridge.sendMessage]는 큐 없이 즉시 실행하고 [JcefBridge.sendMessageChunk]는 `invokeLater`로 큐에 들어간다. 같은 블록에서 청크 다음에
 * `chat`을 바로 보내면 `chat`이 먼저 웹뷰에 도착하고 청크가 뒤에 도착해, 완료된 결과 말풍선이 다시 "스트리밍 중"이 되어 정지 버튼이 남았다.
 * 해결: 청크가 큐에 들어간 다음에 `chat`·`analyze_removed`·`analyze_incomplete`를 같은 `invokeLater` 큐로 보낸다. FIFO라 호출 순서가 곧 도착 순서다.
 * 큐 오버로드는 [JcefBridge.sendMessageChunk]와 같다(`ApplicationManager.getApplication().invokeLater { }`, 기본 ModalityState).
 *
 * @param schedule 한 덩어리 작업을 EDT 큐 뒤에 넣는다. 기본값은 `invokeLater`이고 시험은 가짜 큐를 넣는다.
 */
internal class ResultMessageSender(
    private val sink: ResultSink,
    private val schedule: (() -> Unit) -> Unit = { task -> ApplicationManager.getApplication().invokeLater { task() } }
) {
    /** 분석 결과: (있으면) 추가 본문 청크 → chat → (있으면) analyze_removed. 청크는 큐에 들어가고 나머지는 그 뒤 같은 큐로 간다. */
    fun finishResult(messageId: String, extraText: String?, removedPayload: String?) {
        if (extraText != null) sink.sendMessageChunk(messageId, extraText)
        schedule {
            sink.sendMessage("chat", "", messageId) // 스트리밍 종료 신호
            if (removedPayload != null) sink.sendMessage("analyze_removed", removedPayload, messageId)
        }
    }

    /** 탐색기·검증기 대체 경로로 끝난 분석: chat → analyze_incomplete(원래 순서) */
    fun finishIncomplete(messageId: String, incompleteJson: String) {
        schedule {
            sink.sendMessage("chat", "", messageId)
            sink.sendMessage("analyze_incomplete", incompleteJson, messageId)
        }
    }

    /** /implement: 안내 청크 → chat */
    fun finishImplement(messageId: String, extraText: String) {
        sink.sendMessageChunk(messageId, extraText)
        schedule { sink.sendMessage("chat", "", messageId) }
    }
}
