package com.jinn.inputmethod

import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 本地完全离线语音识别客户端（[SpeechClient] 实现，基于 Sherpa-ONNX）。
 *
 * 特点：
 *  - 100% 本机 CPU 推理，零网络请求、断网/飞行模式同样可用；
 *  - 自动兼容流式（[OnlineRecognizer]，录音中实时输出中间文本）与离线整句（[OfflineRecognizer]，
 *    松手后一次性解码）两大类开源模型（SenseVoice / Paraformer / Whisper / Zipformer / Moonshine / TeleSpeech 等）；
 *  - 同一模型在同一会话内常驻缓存以实现秒级响应；空闲超时（90s）或 [close] 时释放原生内存。
 */
class LocalAsrClient(
    private val prefs: Prefs,
    private val onStateCallback: (LinkState, String?) -> Unit,
    private val onResultCallback: (RecognitionMessage) -> Unit,
) : SpeechClient {

    @Volatile
    override var state: LinkState = LinkState.IDLE
        private set

    private val appContext = prefs.context
    private val main = Handler(Looper.getMainLooper())
    private val idleRunnable = Runnable { onIdleCloseDue() }
    private val connectGen = AtomicLong(0L)

    private val audioLock = Any()
    private val offlineChunks = ArrayList<FloatArray>(32)
    private var totalSamples = 0
    private var streamFedCount = 0
    private var overflowLogged = false
    private val drainScheduled = AtomicBoolean(false)

    @Volatile
    private var taskId: String? = null

    @Volatile
    private var acceptingTask: String? = null

    @Volatile
    private var taskStartMs = 0L

    // 以下字段只在 worker 单线程内访问（无需加锁）
    private var cachedSignature: EngineSignature? = null
    private var offlineRecognizer: OfflineRecognizer? = null
    private var onlineRecognizer: OnlineRecognizer? = null
    private var activeOnlineStream: OnlineStream? = null
    private var activeOnlineTaskId: String? = null
    private var lastPartialText: String = ""

    private data class EngineSignature(
        val modelPath: String,
        val threads: Int,
        val language: String,
        val modelEpoch: Long,
    )

    override fun connect(force: Boolean, userInitiated: Boolean) {
        if (userInitiated) cancelIdleClose()

        val modelId = prefs.localAsrModel
        val notReady = LocalAsrManager.checkReady(appContext, modelId)
        if (notReady != null) {
            connectGen.incrementAndGet()
            worker.execute { releaseEngineLocked() }
            Diagnostics.w(TAG, "connect: $notReady")
            updateState(LinkState.OFFLINE, notReady)
            return
        }
        val loadErr = LocalAsrManager.ensureRuntimeLoaded(appContext)
        if (loadErr != null) {
            connectGen.incrementAndGet()
            updateState(LinkState.OFFLINE, loadErr)
            return
        }
        val modelDir = LocalAsrManager.resolveModelDir(appContext, modelId)
        if (modelDir == null) {
            connectGen.incrementAndGet()
            worker.execute { releaseEngineLocked() }
            updateState(LinkState.OFFLINE, TEXT_MODEL_MISSING)
            return
        }
        val sig = EngineSignature(
            modelPath = modelDir.absolutePath,
            threads = prefs.localAsrThreads,
            language = prefs.localAsrLang,
            modelEpoch = LocalAsrManager.modelEpoch(),
        )
        if (!force && state == LinkState.ONLINE) {
            // 仍检查引擎签名是否变化（例如用户换模型 / 覆盖同 ID 模型 / 改线程或语种）
            val gen = connectGen.get()
            worker.execute {
                if (connectGen.get() != gen) return@execute
                runCatching { ensureEngineLocked(sig) }
                    .onFailure { t ->
                        val reason = describeFailure("离线模型加载失败", t)
                        Diagnostics.e(TAG, "reload failed: $reason", t)
                        updateStateFromWorker(gen, LinkState.OFFLINE, reason)
                    }
            }
            return
        }

        val gen = connectGen.incrementAndGet()
        updateState(LinkState.ONLINE, null)

        // 后台预热模型图，首次说话无需再冷加载；若模型本身损坏立即落回 OFFLINE 提示原因
        worker.execute {
            if (connectGen.get() != gen) return@execute
            runCatching { ensureEngineLocked(sig) }
                .onFailure { t ->
                    val reason = describeFailure("离线模型加载失败", t)
                    Diagnostics.e(TAG, "prewarm failed: $reason", t)
                    updateStateFromWorker(gen, LinkState.OFFLINE, reason)
                }
        }
    }

    override fun beginTask(): String? {
        cancelIdleClose()
        if (state != LinkState.ONLINE) {
            connect(force = true, userInitiated = true)
            if (state != LinkState.ONLINE) return null
        }
        val modelDir = LocalAsrManager.resolveModelDir(appContext, prefs.localAsrModel) ?: run {
            connectGen.incrementAndGet()
            worker.execute { releaseEngineLocked() }
            updateState(LinkState.OFFLINE, TEXT_MODEL_MISSING)
            return null
        }
        val sig = EngineSignature(
            modelPath = modelDir.absolutePath,
            threads = prefs.localAsrThreads,
            language = prefs.localAsrLang,
            modelEpoch = LocalAsrManager.modelEpoch(),
        )

        synchronized(audioLock) {
            offlineChunks.clear()
            totalSamples = 0
            streamFedCount = 0
            overflowLogged = false
        }
        drainScheduled.set(false)
        val gen = connectGen.get()
        val id = UUID.randomUUID().toString()
        taskId = id
        acceptingTask = id
        taskStartMs = System.currentTimeMillis()
        Diagnostics.i(TAG, "beginTask: $id model=${prefs.localAsrModel}")

        worker.execute {
            if (acceptingTask != id || connectGen.get() != gen) return@execute
            runCatching {
                ensureEngineLocked(sig)
                releaseOnlineStreamLocked()
                onlineRecognizer?.let { rec ->
                    activeOnlineStream = rec.createStream()
                    activeOnlineTaskId = id
                    lastPartialText = ""
                    // 冷加载期间已经到达的音频切片立刻补喂，绝不丢失开头语音
                    drainOnlineChunksLocked(id)
                }
            }.onFailure { t ->
                val reason = describeFailure("启动离线识别失败", t)
                Diagnostics.e(TAG, "beginTask worker failed: $reason", t)
                failTaskFromWorker(id, gen, reason)
            }
        }
        return id
    }

    override fun sendChunk(pcmFloat32LittleEndian: ByteArray) {
        val id = taskId ?: return
        if (pcmFloat32LittleEndian.size < 4) return
        val samples = bytesToFloatArray(pcmFloat32LittleEndian)
        if (samples.isEmpty()) return

        synchronized(audioLock) {
            // 流式路径已喂走的切片会被置为空数组释放内存，因此只有未喂入的离线缓冲受 180 秒上限约束
            if (streamFedCount == 0 && totalSamples + samples.size > MAX_OFFLINE_SAMPLES) {
                if (!overflowLogged) {
                    overflowLogged = true
                    Diagnostics.w(TAG, "离线音频缓冲已达上限（180 秒），后续片段丢弃")
                }
                return
            }
            totalSamples += samples.size
            offlineChunks.add(samples)
        }

        // 合并式调度流式增量喂入：无跨线程裸读 onlineRecognizer，模型未加载完时切片安全留在缓冲中
        if (drainScheduled.compareAndSet(false, true)) {
            worker.execute {
                drainScheduled.set(false)
                drainOnlineChunksLocked(id)
            }
        }
    }

    override fun endTask(): Boolean {
        val id = taskId ?: return false
        taskId = null
        val chunks: List<FloatArray>
        val unfedFrom: Int
        val count: Int
        synchronized(audioLock) {
            count = totalSamples
            unfedFrom = streamFedCount
            chunks = ArrayList(offlineChunks)
            offlineChunks.clear()
            totalSamples = 0
            streamFedCount = 0
        }
        if (count == 0) {
            Diagnostics.w(TAG, "endTask: 未采集到音频 taskId=$id")
            acceptingTask = null
            worker.execute { releaseOnlineStreamLocked() }
            return false
        }

        val modelDir = LocalAsrManager.resolveModelDir(appContext, prefs.localAsrModel)
        if (modelDir == null) {
            acceptingTask = null
            connectGen.incrementAndGet()
            worker.execute { releaseEngineLocked() }
            updateState(LinkState.OFFLINE, TEXT_MODEL_MISSING)
            return false
        }
        val sig = EngineSignature(
            modelPath = modelDir.absolutePath,
            threads = prefs.localAsrThreads,
            language = prefs.localAsrLang,
            modelEpoch = LocalAsrManager.modelEpoch(),
        )
        val gen = connectGen.get()
        val startMs = taskStartMs
        Diagnostics.i(TAG, "endTask: 开始离线解码 taskId=$id samples=$count")

        worker.execute {
            if (acceptingTask != id || connectGen.get() != gen) {
                releaseOnlineStreamLocked()
                return@execute
            }
            try {
                ensureEngineLocked(sig)
                val text = decodeFinalLocked(id, chunks, unfedFrom, count)
                val dur = (System.currentTimeMillis() - startMs) / 1000.0
                postResultIfAccepting(id, RecognitionMessage(id, isFinal = true, duration = dur, text = text))
                Diagnostics.i(TAG, "endTask: 离线解码完成 taskId=$id textLen=${text.length} dur=${String.format("%.2f", dur)}s")
            } catch (t: Throwable) {
                releaseOnlineStreamLocked()
                val reason = describeFailure("离线识别失败", t)
                Diagnostics.e(TAG, "endTask decode error: $reason", t)
                failTaskFromWorker(id, gen, reason)
            }
        }
        return true
    }

    override fun cancelTask(): Boolean {
        if (taskId == null && acceptingTask == null) return false
        val id = taskId
        taskId = null
        acceptingTask = null
        synchronized(audioLock) {
            offlineChunks.clear()
            totalSamples = 0
            streamFedCount = 0
        }
        drainScheduled.set(false)
        worker.execute { releaseOnlineStreamLocked() }
        Diagnostics.i(TAG, "cancelTask: 已取消离线识别 taskId=$id")
        return true
    }

    override fun close() {
        cancelIdleClose()
        connectGen.incrementAndGet()
        taskId = null
        acceptingTask = null
        synchronized(audioLock) {
            offlineChunks.clear()
            totalSamples = 0
            streamFedCount = 0
        }
        drainScheduled.set(false)
        worker.execute { releaseEngineLocked() }
        updateState(LinkState.IDLE, null)
        Diagnostics.i(TAG, "close: 离线引擎已调度释放")
    }

    override fun scheduleIdleClose(delayMs: Long) {
        main.removeCallbacks(idleRunnable)
        main.postDelayed(idleRunnable, delayMs)
    }

    override fun cancelIdleClose() {
        main.removeCallbacks(idleRunnable)
    }

    fun releaseIfIdle() {
        if (taskId == null && acceptingTask == null && state != LinkState.OFFLINE) {
            Diagnostics.i(TAG, "系统内存紧张且当前空闲，卸载离线语音模型")
            close()
        }
    }

    private fun onIdleCloseDue() {
        if (taskId != null || acceptingTask != null) return
        if (state != LinkState.ONLINE) return
        connectGen.incrementAndGet()
        worker.execute { releaseEngineLocked() }
        updateState(LinkState.IDLE, null)
        Diagnostics.i(TAG, "空闲超时：已释放离线识别引擎内存")
    }

    private fun drainOnlineChunksLocked(id: String) {
        if (acceptingTask != id || activeOnlineTaskId != id) return
        val rec = onlineRecognizer ?: return
        val stream = activeOnlineStream ?: return
        val batch = ArrayList<FloatArray>()
        synchronized(audioLock) {
            if (taskId != id && acceptingTask != id) return
            while (streamFedCount < offlineChunks.size) {
                val c = offlineChunks[streamFedCount]
                if (c.isNotEmpty()) batch.add(c)
                // 已喂入流式状态机后立即释放引用，防止长时间流式说话堆积音频内存
                offlineChunks[streamFedCount] = EMPTY_FLOAT_ARRAY
                streamFedCount++
            }
        }
        if (batch.isEmpty()) return
        runCatching {
            for (c in batch) {
                stream.acceptWaveform(c, SAMPLE_RATE)
            }
            while (rec.isReady(stream)) {
                rec.decode(stream)
            }
            val partial = rec.getResult(stream).text.trim()
            if (partial.isNotEmpty() && partial != lastPartialText && acceptingTask == id) {
                lastPartialText = partial
                val dur = (System.currentTimeMillis() - taskStartMs) / 1000.0
                postResultIfAccepting(id, RecognitionMessage(id, isFinal = false, duration = dur, text = partial))
            }
        }.onFailure { t ->
            Diagnostics.w(TAG, "流式增量解码异常: ${t.message}")
        }
    }

    private fun ensureEngineLocked(sig: EngineSignature) {
        if (cachedSignature == sig && (offlineRecognizer != null || onlineRecognizer != null)) return
        releaseEngineLocked()
        val loadErr = LocalAsrManager.ensureRuntimeLoaded(appContext)
        if (loadErr != null) throw IllegalStateException(loadErr)
        val detected = LocalAsrModelDetector.detect(
            modelDir = java.io.File(sig.modelPath),
            numThreads = sig.threads,
            language = sig.language,
        ) ?: throw IllegalStateException("未识别到有效的离线模型结构")
        when (detected) {
            is DetectedLocalModel.Streaming -> {
                onlineRecognizer = OnlineRecognizer(assetManager = null, config = detected.config)
            }
            is DetectedLocalModel.Offline -> {
                offlineRecognizer = OfflineRecognizer(assetManager = null, config = detected.config)
            }
        }
        cachedSignature = sig
        Diagnostics.i(TAG, "已载入离线模型 arch=${detected.archLabel} threads=${sig.threads}")
    }

    private fun decodeFinalLocked(id: String, chunks: List<FloatArray>, unfedFrom: Int, totalCount: Int): String {
        val online = onlineRecognizer
        if (online != null) {
            val stream = if (activeOnlineTaskId == id && activeOnlineStream != null) {
                val existing = activeOnlineStream!!
                // 把 endTask 前尚未被增量喂入的尾巴补齐
                for (i in unfedFrom.coerceIn(0, chunks.size) until chunks.size) {
                    val c = chunks[i]
                    if (c.isNotEmpty()) existing.acceptWaveform(c, SAMPLE_RATE)
                }
                existing
            } else {
                releaseOnlineStreamLocked()
                val s = online.createStream()
                for (c in chunks) {
                    if (c.isNotEmpty()) s.acceptWaveform(c, SAMPLE_RATE)
                }
                s
            }
            try {
                // 末尾补 0.5 秒静音，确保 CTC / Transducer 尾音节完整吐出
                stream.acceptWaveform(FloatArray(TAIL_PAD_SAMPLES), SAMPLE_RATE)
                stream.inputFinished()
                while (online.isReady(stream)) {
                    online.decode(stream)
                }
                return online.getResult(stream).text.trim()
            } finally {
                if (activeOnlineStream === stream) {
                    activeOnlineStream = null
                    activeOnlineTaskId = null
                }
                stream.release()
            }
        }

        val offline = offlineRecognizer ?: throw IllegalStateException("离线识别引擎未初始化")
        val actualCount = chunks.sumOf { it.size }.coerceAtMost(totalCount)
        val merged = FloatArray(actualCount)
        var offset = 0
        for (c in chunks) {
            if (c.isEmpty() || offset >= actualCount) continue
            val n = minOf(c.size, actualCount - offset)
            System.arraycopy(c, 0, merged, offset, n)
            offset += n
        }
        val stream = offline.createStream()
        try {
            stream.acceptWaveform(merged, SAMPLE_RATE)
            offline.decode(stream)
            return offline.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    private fun releaseOnlineStreamLocked() {
        runCatching { activeOnlineStream?.release() }
        activeOnlineStream = null
        activeOnlineTaskId = null
        lastPartialText = ""
    }

    private fun releaseEngineLocked() {
        releaseOnlineStreamLocked()
        runCatching { offlineRecognizer?.release() }
        runCatching { onlineRecognizer?.release() }
        offlineRecognizer = null
        onlineRecognizer = null
        cachedSignature = null
    }

    private fun updateState(next: LinkState, detail: String?) {
        state = next
        val safeDetail = SpeechErrorText.scrub(detail)
        main.post { onStateCallback(next, safeDetail) }
    }

    private fun updateStateFromWorker(expectedGen: Long, next: LinkState, detail: String?) {
        val safeDetail = SpeechErrorText.scrub(detail)
        main.post {
            if (connectGen.get() != expectedGen) return@post
            state = next
            onStateCallback(next, safeDetail)
        }
    }

    private fun failTaskFromWorker(id: String, expectedGen: Long, reason: String) {
        val safeDetail = SpeechErrorText.scrub(reason)
        main.post {
            if (connectGen.get() != expectedGen || acceptingTask != id) return@post
            taskId = null
            acceptingTask = null
            state = LinkState.OFFLINE
            onStateCallback(LinkState.OFFLINE, safeDetail)
        }
    }

    /** 投递结果前在主线程原子复查任务归属，杜绝取消或切新任务后的迟到结果串台。 */
    private fun postResultIfAccepting(id: String, msg: RecognitionMessage) {
        main.post {
            if (acceptingTask != id) return@post
            if (msg.isFinal) acceptingTask = null
            onResultCallback(msg)
        }
    }

    private fun describeFailure(prefix: String, t: Throwable): String {
        val raw = SpeechErrorText.scrub(t.message)
        return if (raw.isNullOrBlank()) "$prefix（${t.javaClass.simpleName}）" else "$prefix：${raw.take(96)}"
    }

    companion object {
        private const val TAG = "LocalAsrClient"
        private const val SAMPLE_RATE = 16000
        private const val MAX_OFFLINE_SAMPLES = SAMPLE_RATE * 180
        private const val TAIL_PAD_SAMPLES = SAMPLE_RATE / 2
        private const val TEXT_MODEL_MISSING = "未安装或未选择有效的离线语音模型"
        private val EMPTY_FLOAT_ARRAY = FloatArray(0)

        /** 进程级单线程推理池：串行访问原生 ONNX 图，避免多实例抢占内存与 CPU */
        private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "jinn-local-asr").apply { isDaemon = true }
        }

        /** 将 MicRecorder 产出的 float32 小端字节数组转为 Sherpa-ONNX 所需的 FloatArray。 */
        internal fun bytesToFloatArray(pcmFloat32LittleEndian: ByteArray): FloatArray {
            val count = pcmFloat32LittleEndian.size / 4
            if (count == 0) return FloatArray(0)
            val out = FloatArray(count)
            ByteBuffer.wrap(pcmFloat32LittleEndian, 0, count * 4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .asFloatBuffer()
                .get(out)
            return out
        }
    }
}
