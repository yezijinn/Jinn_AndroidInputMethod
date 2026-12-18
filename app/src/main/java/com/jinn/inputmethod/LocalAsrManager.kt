package com.jinn.inputmethod

import android.content.Context
import android.os.Build
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineDolphinModelConfig
import com.k2fsa.sherpa.onnx.OfflineFireRedAsrCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineFireRedAsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineFunAsrNanoModelConfig
import com.k2fsa.sherpa.onnx.OfflineMedAsrCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineOmnilingualAsrCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWenetCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OfflineZipformerCtcModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineNeMoCtcModelConfig
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.ZipInputStream

/** 开源离线语音模型预设条目（纯数据，供页面列表与一键下载使用）。 */
internal data class LocalAsrPreset(
    val id: String,
    val title: String,
    val sizeMb: Int,
    val summary: String,
    val archiveName: String,
    val urls: List<String>,
    /** 归档的 SHA-256（小写十六进制）；null 表示未知，跳过校验。 */
    val sha256: String? = null,
)

/** 本机已安装的离线模型元数据。 */
internal data class InstalledLocalModel(
    val id: String,
    val dir: File,
    val archLabel: String,
    val streaming: Boolean,
    val bytes: Long,
)

/** 自动识别出的模型结构与对应的 Sherpa-ONNX 原生配置。 */
internal sealed class DetectedLocalModel {
    abstract val archLabel: String

    data class Streaming(
        override val archLabel: String,
        val config: OnlineRecognizerConfig,
    ) : DetectedLocalModel()

    data class Offline(
        override val archLabel: String,
        val config: OfflineRecognizerConfig,
    ) : DetectedLocalModel()
}

/**
 * 通用开源离线模型目录自动识别器（纯 JVM 可测，不依赖 Android Context）。
 *
 * 根据目录内实际文件（`.onnx` / `.ort` / `tokens.txt` 等）及目录名自动匹配对应的
 * Sherpa-ONNX 模型配置，兼容流式 Zipformer / Paraformer / NeMo CTC 与离线 SenseVoice /
 * Paraformer / Whisper / Moonshine / Zipformer / TeleSpeech / FireRedAsr / Wenet / Dolphin /
 * FunASR-Nano 等多家族开源模型；同族同时存在 `.int8.onnx` 与 `.onnx` 时优先选用 int8。
 */
internal object LocalAsrModelDetector {

    fun detect(
        modelDir: File,
        numThreads: Int = 2,
        language: String = "",
    ): DetectedLocalModel? {
        if (!modelDir.isDirectory) return null
        val threads = numThreads.coerceIn(1, 4)
        val lang = language.trim().lowercase(Locale.ROOT).takeUnless { it == "auto" }.orEmpty()
        val allFiles = collectFiles(modelDir)
        if (allFiles.isEmpty()) return null

        val hintFileText = runCatching {
            val hf = File(modelDir, LocalAsrManager.ARCH_HINT_FILE)
            if (hf.isFile) hf.readText(Charsets.UTF_8).trim() else ""
        }.getOrDefault("")
        val dirHint = (modelDir.name + " " + hintFileText + " " + allFiles.joinToString(" ") { it.name }).lowercase(Locale.ROOT)
        val tokens = allFiles.firstOrNull { it.name.equals("tokens.txt", ignoreCase = true) }
            ?: allFiles.firstOrNull { it.name.endsWith("tokens.txt", ignoreCase = true) }

        val onnxFiles = allFiles.filter { it.name.endsWith(".onnx", ignoreCase = true) }
        val ortFiles = allFiles.filter { it.name.endsWith(".ort", ignoreCase = true) }

        fun pickModel(predicate: (File) -> Boolean): File? {
            val hits = onnxFiles.filter(predicate)
            return hits.firstOrNull { ".int8." in it.name.lowercase(Locale.ROOT) }
                ?: hits.firstOrNull { ".fp16." in it.name.lowercase(Locale.ROOT) }
                ?: hits.firstOrNull()
        }

        val encoderOnnx = pickModel { "encoder" in it.name.lowercase(Locale.ROOT) && "adaptor" !in it.name.lowercase(Locale.ROOT) }
        val decoderOnnx = pickModel { "decoder" in it.name.lowercase(Locale.ROOT) }
        val joinerOnnx = pickModel { "joiner" in it.name.lowercase(Locale.ROOT) }
        val singleOnnx = pickModel {
            val n = it.name.lowercase(Locale.ROOT)
            "model" in n || (onnxFiles.size == 1)
        }

        // 1. FunASR-Nano（无 tokens.txt，含 encoder_adaptor + llm + embedding + tokenizer 目录）
        val adaptor = pickModel { "encoder_adaptor" in it.name.lowercase(Locale.ROOT) }
        val llm = pickModel { it.name.lowercase(Locale.ROOT).startsWith("llm") }
        val emb = pickModel { "embedding" in it.name.lowercase(Locale.ROOT) }
        if (adaptor != null && llm != null && emb != null) {
            val tokDir = modelDir.listFiles()?.firstOrNull { it.isDirectory && File(it, "tokenizer.json").isFile }
                ?: modelDir
            return DetectedLocalModel.Offline(
                archLabel = "FunASR-Nano",
                config = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = OfflineModelConfig(
                        funasrNano = OfflineFunAsrNanoModelConfig(
                            encoderAdaptor = adaptor.absolutePath,
                            llm = llm.absolutePath,
                            embedding = emb.absolutePath,
                            tokenizer = tokDir.absolutePath,
                            language = lang,
                        ),
                        numThreads = threads,
                        tokens = "",
                    ),
                ),
            )
        }

        // 其余全部模型族均需 tokens.txt
        if (tokens == null) return null
        val tokensPath = tokens.absolutePath

        // 2. Moonshine v2（encoder_model.ort/.onnx + decoder_model_merged.ort/.onnx）
        val moonEncOrt = ortFiles.firstOrNull { "encoder" in it.name.lowercase(Locale.ROOT) }
        val moonDecOrt = ortFiles.firstOrNull { "merged" in it.name.lowercase(Locale.ROOT) || "decoder" in it.name.lowercase(Locale.ROOT) }
        val moonMergedDecOnnx = pickModel { "merged" in it.name.lowercase(Locale.ROOT) && "decoder" in it.name.lowercase(Locale.ROOT) }
        val moonV2Enc = moonEncOrt ?: if (moonMergedDecOnnx != null || "moonshine" in dirHint) encoderOnnx else null
        val moonV2Dec = moonDecOrt ?: moonMergedDecOnnx ?: if ("moonshine" in dirHint) decoderOnnx else null
        if (moonV2Enc != null && moonV2Dec != null) {
            return DetectedLocalModel.Offline(
                archLabel = "Moonshine v2",
                config = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = OfflineModelConfig(
                        moonshine = OfflineMoonshineModelConfig(
                            encoder = moonV2Enc.absolutePath,
                            mergedDecoder = moonV2Dec.absolutePath,
                        ),
                        tokens = tokensPath,
                        numThreads = threads,
                    ),
                ),
            )
        }

        // 3. Moonshine v1（preprocess + encode + uncached_decode + cached_decode）
        val moonPre = pickModel { "preprocess" in it.name.lowercase(Locale.ROOT) }
        val moonEnc = pickModel { it.name.lowercase(Locale.ROOT).startsWith("encode") }
        val moonUncached = pickModel { "uncached" in it.name.lowercase(Locale.ROOT) }
        val moonCached = pickModel { "cached" in it.name.lowercase(Locale.ROOT) && "uncached" !in it.name.lowercase(Locale.ROOT) }
        if (moonPre != null && moonEnc != null && moonUncached != null && moonCached != null) {
            return DetectedLocalModel.Offline(
                archLabel = "Moonshine",
                config = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = OfflineModelConfig(
                        moonshine = OfflineMoonshineModelConfig(
                            preprocessor = moonPre.absolutePath,
                            encoder = moonEnc.absolutePath,
                            uncachedDecoder = moonUncached.absolutePath,
                            cachedDecoder = moonCached.absolutePath,
                        ),
                        tokens = tokensPath,
                        numThreads = threads,
                    ),
                ),
            )
        }

        // 4. 流式模型判定（目录名含 streaming，或 encoder 文件名含 chunk-）
        val isStreaming = "streaming" in dirHint ||
            (encoderOnnx != null && "chunk-" in encoderOnnx.name.lowercase(Locale.ROOT))

        if (isStreaming) {
            if (encoderOnnx != null && decoderOnnx != null && joinerOnnx != null) {
                val mType = when {
                    "zipformer2" in dirHint || "chunk-" in encoderOnnx.name.lowercase(Locale.ROOT) -> "zipformer2"
                    "zipformer" in dirHint -> "zipformer"
                    else -> ""
                }
                return DetectedLocalModel.Streaming(
                    archLabel = "流式 Transducer",
                    config = OnlineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                        modelConfig = OnlineModelConfig(
                            transducer = OnlineTransducerModelConfig(
                                encoder = encoderOnnx.absolutePath,
                                decoder = decoderOnnx.absolutePath,
                                joiner = joinerOnnx.absolutePath,
                            ),
                            tokens = tokensPath,
                            numThreads = threads,
                            modelType = mType,
                        ),
                        enableEndpoint = false,
                    ),
                )
            }
            if (encoderOnnx != null && decoderOnnx != null && "paraformer" in dirHint) {
                return DetectedLocalModel.Streaming(
                    archLabel = "流式 Paraformer",
                    config = OnlineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                        modelConfig = OnlineModelConfig(
                            paraformer = OnlineParaformerModelConfig(
                                encoder = encoderOnnx.absolutePath,
                                decoder = decoderOnnx.absolutePath,
                            ),
                            tokens = tokensPath,
                            numThreads = threads,
                            modelType = "paraformer",
                        ),
                        enableEndpoint = false,
                    ),
                )
            }
            if (singleOnnx != null) {
                val modelCfg = if ("nemo" in dirHint) {
                    OnlineModelConfig(
                        neMoCtc = OnlineNeMoCtcModelConfig(model = singleOnnx.absolutePath),
                        tokens = tokensPath,
                        numThreads = threads,
                    )
                } else {
                    OnlineModelConfig(
                        zipformer2Ctc = OnlineZipformer2CtcModelConfig(model = singleOnnx.absolutePath),
                        tokens = tokensPath,
                        numThreads = threads,
                    )
                }
                return DetectedLocalModel.Streaming(
                    archLabel = if ("nemo" in dirHint) "流式 NeMo CTC" else "流式 Zipformer CTC",
                    config = OnlineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                        modelConfig = modelCfg,
                        enableEndpoint = false,
                    ),
                )
            }
            return null
        }

        // 5. 离线 Transducer / Zipformer / NeMo Parakeet（encoder + decoder + joiner）
        if (encoderOnnx != null && decoderOnnx != null && joinerOnnx != null) {
            val isNemo = "nemo" in dirHint || "parakeet" in dirHint
            return DetectedLocalModel.Offline(
                archLabel = if (isNemo) "NeMo Transducer" else "Zipformer Transducer",
                config = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = OfflineModelConfig(
                        transducer = OfflineTransducerModelConfig(
                            encoder = encoderOnnx.absolutePath,
                            decoder = decoderOnnx.absolutePath,
                            joiner = joinerOnnx.absolutePath,
                        ),
                        tokens = tokensPath,
                        numThreads = threads,
                        modelType = if (isNemo) "nemo_transducer" else "transducer",
                    ),
                ),
            )
        }

        // 6. 离线双文件（Whisper / FireRedAsr）
        if (encoderOnnx != null && decoderOnnx != null) {
            if ("fire-red" in dirHint || "firered" in dirHint) {
                return DetectedLocalModel.Offline(
                    archLabel = "FireRedASR",
                    config = OfflineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                        modelConfig = OfflineModelConfig(
                            fireRedAsr = OfflineFireRedAsrModelConfig(
                                encoder = encoderOnnx.absolutePath,
                                decoder = decoderOnnx.absolutePath,
                            ),
                            tokens = tokensPath,
                            numThreads = threads,
                        ),
                    ),
                )
            }
            val whisperLang = lang.ifEmpty { if (".en" in dirHint) "en" else "zh" }
            return DetectedLocalModel.Offline(
                archLabel = "Whisper",
                config = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = OfflineModelConfig(
                        whisper = OfflineWhisperModelConfig(
                            encoder = encoderOnnx.absolutePath,
                            decoder = decoderOnnx.absolutePath,
                            language = whisperLang,
                            task = "transcribe",
                        ),
                        tokens = tokensPath,
                        numThreads = threads,
                    ),
                ),
            )
        }

        // 7. 离线单文件（SenseVoice / Paraformer / Zipformer-CTC / TeleSpeech / Wenet / Dolphin / FireRedCTC / NeMo）
        if (singleOnnx != null) {
            val p = singleOnnx.absolutePath
            val (label, cfg) = when {
                "sense-voice" in dirHint || "sensevoice" in dirHint -> "SenseVoice" to OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = p,
                        language = lang,
                        useInverseTextNormalization = true,
                    ),
                    tokens = tokensPath,
                    numThreads = threads,
                )
                "telespeech" in dirHint -> "TeleSpeech CTC" to OfflineModelConfig(
                    teleSpeech = p,
                    tokens = tokensPath,
                    numThreads = threads,
                    modelType = "telespeech_ctc",
                )
                "zipformer" in dirHint -> "Zipformer CTC" to OfflineModelConfig(
                    zipformerCtc = OfflineZipformerCtcModelConfig(model = p),
                    tokens = tokensPath,
                    numThreads = threads,
                )
                "wenet" in dirHint -> "WeNet CTC" to OfflineModelConfig(
                    wenetCtc = OfflineWenetCtcModelConfig(model = p),
                    tokens = tokensPath,
                    numThreads = threads,
                )
                "dolphin" in dirHint -> "Dolphin CTC" to OfflineModelConfig(
                    dolphin = OfflineDolphinModelConfig(model = p),
                    tokens = tokensPath,
                    numThreads = threads,
                )
                "fire-red" in dirHint || "firered" in dirHint -> "FireRedASR CTC" to OfflineModelConfig(
                    fireRedAsrCtc = OfflineFireRedAsrCtcModelConfig(model = p),
                    tokens = tokensPath,
                    numThreads = threads,
                )
                "omnilingual" in dirHint -> "Omnilingual CTC" to OfflineModelConfig(
                    omnilingual = OfflineOmnilingualAsrCtcModelConfig(model = p),
                    tokens = tokensPath,
                    numThreads = threads,
                )
                "medasr" in dirHint -> "MedASR CTC" to OfflineModelConfig(
                    medasr = OfflineMedAsrCtcModelConfig(model = p),
                    tokens = tokensPath,
                    numThreads = threads,
                )
                "nemo" in dirHint || "parakeet" in dirHint -> "NeMo CTC" to OfflineModelConfig(
                    nemo = OfflineNemoEncDecCtcModelConfig(model = p),
                    tokens = tokensPath,
                    numThreads = threads,
                )
                else -> "Paraformer" to OfflineModelConfig(
                    paraformer = OfflineParaformerModelConfig(model = p),
                    tokens = tokensPath,
                    numThreads = threads,
                    modelType = "paraformer",
                )
            }
            return DetectedLocalModel.Offline(
                archLabel = label,
                config = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = cfg,
                ),
            )
        }

        return null
    }

    private fun collectFiles(root: File, depth: Int = 0): List<File> {
        if (depth > 3) return emptyList()
        val out = ArrayList<File>()
        val children = root.listFiles() ?: return out
        for (c in children) {
            if (c.isFile) out += c
            else if (c.isDirectory && !c.name.startsWith(".")) out += collectFiles(c, depth + 1)
        }
        return out
    }
}

/**
 * 本地离线语音运行库（Sherpa-ONNX v2.0.3 `.so`）与开源模型包管理器。
 *
 * 目录固定在 `context.noBackupFilesDir/offline_asr/`：
 *  - 自动排除在 Android Auto Backup 与换机迁移之外，不挤占 25MB 系统备份配额；
 *  - 主 APK 不打包任何 `.so` 与权重，严格守住 `< 5MB` 体积上限；
 *  - 运行库按设备 ABI 用 HTTP Range 从官方 `.aar` 仅拉取所需 2 个 `.so`（arm64 约 10.7MB），
 *    落盘后置只读（`setReadOnly()`）满足 Android 14 动态代码加载安全策略。
 */
internal object LocalAsrManager {

    private const val TAG = "LocalAsrManager"
    const val ROOT_DIR_NAME = "offline_asr"
    private const val RUNTIME_DIR_NAME = "runtime"
    private const val MODELS_DIR_NAME = "models"

    const val RUNTIME_VERSION = "2.0.3"
    const val LIB_ORT = "libonnxruntime.so"
    const val LIB_JNI = "libsherpa-onnx-jni.so"
    internal const val ARCH_HINT_FILE = ".arch_hint"
    private const val MIN_SO_BYTES = 64 * 1024L
    private const val MAX_ARCHIVE_FILES = 512

    private val SUPPORTED_ABIS = setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

    private val RUNTIME_AAR_URLS = listOf(
        "https://hf-mirror.com/csukuangfj2/sherpa-onnx-libs/resolve/main/android/aar/sherpa-onnx-$RUNTIME_VERSION.aar",
        "https://huggingface.co/csukuangfj2/sherpa-onnx-libs/resolve/main/android/aar/sherpa-onnx-$RUNTIME_VERSION.aar",
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$RUNTIME_VERSION/sherpa-onnx-$RUNTIME_VERSION.aar",
    )

    private const val GH_MODELS_BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
    private const val GH_PROXY_PRIMARY = "https://gh-proxy.com/"
    private const val GH_PROXY_SECONDARY = "https://ghproxy.net/"
    private const val MODEL_PART_SUFFIX = ".part"

    /** 未完成的下载件保留时长：太短会让「隔一会儿再试」从头开始，太长则白占空间。 */
    private const val PART_KEEP_MS = 12L * 3600 * 1000

    /** 三条下载源：两个公益 GitHub 镜像优先，GitHub 直链兜底。 */
    private fun modelUrls(archiveName: String): List<String> = listOf(
        GH_PROXY_PRIMARY + GH_MODELS_BASE + archiveName,
        GH_PROXY_SECONDARY + GH_MODELS_BASE + archiveName,
        GH_MODELS_BASE + archiveName,
    )

    val PRESETS: List<LocalAsrPreset> = listOf(
        LocalAsrPreset(
            id = "streaming-zipformer-small-ctc-zh-int8",
            title = "Zipformer 超轻量流式中文（21 MB，推荐）",
            sizeMb = 21,
            summary = "体积最小，支持边说边出字，低配机型也能流畅跑",
            archiveName = "sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01.tar.bz2",
            urls = modelUrls("sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01.tar.bz2"),
            sha256 = "b3b309f7ce4a737195fcc6963ea19b0653a7d3401580af5ae0d3e284cbb71f0b",
        ),
        LocalAsrPreset(
            id = "zipformer-ctc-small-zh-int8",
            title = "Zipformer 离线中文小模型（51 MB）",
            sizeMb = 51,
            summary = "整句离线识别，中文清晰度高、速度较快",
            archiveName = "sherpa-onnx-zipformer-ctc-small-zh-int8-2025-07-16.tar.bz2",
            urls = modelUrls("sherpa-onnx-zipformer-ctc-small-zh-int8-2025-07-16.tar.bz2"),
            sha256 = "6a71c0cc442ba85ac1455ca23e4561e2a1ef18e55269a184a649d54e9cd0524c",
        ),
        LocalAsrPreset(
            id = "paraformer-zh-small",
            title = "FunASR Paraformer 中文高准版（78 MB）",
            sizeMb = 78,
            summary = "阿里开源 Paraformer，普通话与中英混说准确率高",
            archiveName = "sherpa-onnx-paraformer-zh-small-2024-03-09.tar.bz2",
            urls = modelUrls("sherpa-onnx-paraformer-zh-small-2024-03-09.tar.bz2"),
            sha256 = "da92b3db5218c5be53aad53e57d1b6e63e7fc98a0e054fbdd6dbe18e9c6b1450",
        ),
        LocalAsrPreset(
            id = "moonshine-base-zh-quant",
            title = "Moonshine Base 中文量化版（100 MB）",
            sizeMb = 100,
            summary = "开源轻量端侧编码解码模型，离线短句响应快",
            archiveName = "sherpa-onnx-moonshine-base-zh-quantized-2026-02-27.tar.bz2",
            urls = modelUrls("sherpa-onnx-moonshine-base-zh-quantized-2026-02-27.tar.bz2"),
            sha256 = "6495d4240f66bcdd2bbbbfefaa687c463150d467854001270934e88940b733c1",
        ),
        LocalAsrPreset(
            id = "whisper-tiny",
            title = "OpenAI Whisper Tiny 多语种（116 MB）",
            sizeMb = 116,
            summary = "开源 Whisper，支持 99 种语言离线转写",
            archiveName = "sherpa-onnx-whisper-tiny.tar.bz2",
            urls = modelUrls("sherpa-onnx-whisper-tiny.tar.bz2"),
            sha256 = "c46116994e539aa165266d96b325252728429c12535eb9d8b6a2b10f129e66b1",
        ),
        LocalAsrPreset(
            id = "sense-voice-small-int8",
            title = "SenseVoice 中英粤日韩全能版（166 MB）",
            sizeMb = 166,
            summary = "支持中/英/粤/日/韩，自带标点与数字反正则化",
            archiveName = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09.tar.bz2",
            urls = modelUrls("sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09.tar.bz2"),
            sha256 = "7305f7905bfcf77fa0b39388a313f3da35c68d971661a65475b56fb2162c8e63",
        ),
        LocalAsrPreset(
            id = "telespeech-ctc-zh-int8",
            title = "TeleSpeech 中文多方言版（183 MB）",
            sizeMb = 183,
            summary = "支持普通话及多种中文方言离线识别",
            archiveName = "sherpa-onnx-telespeech-ctc-int8-zh-2024-06-04.tar.bz2",
            urls = modelUrls("sherpa-onnx-telespeech-ctc-int8-zh-2024-06-04.tar.bz2"),
            sha256 = "a99439d32ae3b0d8e22e55e36d438894c9712d749eca832dd92d08a7f9af659b",
        ),
    )

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                val reqUrl = chain.request().url.toString()
                validateDownloadUrl(reqUrl).getOrElse {
                    throw IOException(it.message ?: "下载地址不受支持")
                }
                chain.proceed(chain.request())
            }
            .build()
    }

    private val activeCall = AtomicReference<Call?>()
    private val modelEpochCounter = AtomicLong(0L)
    private val installLock = Any()
    private val activeInstalls = AtomicInteger(0)

    private inline fun <T> withInstallLock(block: () -> T): T {
        activeInstalls.incrementAndGet()
        try {
            synchronized(installLock) { return block() }
        } finally {
            activeInstalls.decrementAndGet()
        }
    }

    fun modelEpoch(): Long = modelEpochCounter.get()

    /** 立即中断在途下载网络连接，供取消按钮与页面销毁调用。 */
    fun cancelActiveDownload() {
        activeCall.getAndSet(null)?.cancel()
    }

    private inline fun <T> executeCall(req: Request, isCancelled: () -> Boolean, block: (Response) -> T): T {
        if (isCancelled()) throw IOException("已取消")
        val call = http.newCall(req)
        activeCall.set(call)
        try {
            if (isCancelled()) {
                call.cancel()
                throw IOException("已取消")
            }
            return call.execute().use(block)
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    /** 清理上次异常中断或进程被杀残留的 `.tmp` / `.old` 目录（安装进行中跳过，避免误删在途临时目录）。 */
    fun cleanupStaleTemps(context: Context) {
        if (activeInstalls.get() > 0) return
        synchronized(installLock) {
            if (activeInstalls.get() > 0) return
            val dirs = listOf(File(rootDir(context), RUNTIME_DIR_NAME), modelsDir(context))
            for (parent in dirs) {
                if (!parent.isDirectory) continue
                val now = System.currentTimeMillis()
                for (child in parent.listFiles().orEmpty()) {
                    when {
                        child.name.endsWith(".tmp") || child.name.endsWith(".old") ->
                            deleteRecursivelySafe(child)
                        child.name.endsWith(MODEL_PART_SUFFIX) &&
                            now - child.lastModified() > PART_KEEP_MS -> child.delete()
                    }
                }
            }
        }
    }

    private fun deleteRecursivelySafe(target: File): Boolean {
        if (!target.exists()) return true
        if (target.isDirectory) {
            target.setWritable(true)
            for (child in target.listFiles().orEmpty()) {
                deleteRecursivelySafe(child)
            }
        } else if (!target.canWrite()) {
            target.setWritable(true)
        }
        return target.delete()
    }

    @Volatile
    private var nativeLoaded = false

    fun pickSupportedAbi(abis: Array<String> = Build.SUPPORTED_ABIS ?: emptyArray()): String? =
        abis.firstOrNull { it in SUPPORTED_ABIS }

    fun rootDir(context: Context): File = File(context.noBackupFilesDir, ROOT_DIR_NAME)

    fun runtimeDir(context: Context, abi: String? = pickSupportedAbi()): File? {
        val a = abi ?: return null
        return File(File(rootDir(context), RUNTIME_DIR_NAME), a)
    }

    fun modelsDir(context: Context): File = File(rootDir(context), MODELS_DIR_NAME)

    fun isRuntimeInstalled(context: Context): Boolean {
        val dir = runtimeDir(context) ?: return false
        val ort = File(dir, LIB_ORT)
        val jni = File(dir, LIB_JNI)
        return ort.isFile && ort.length() >= MIN_SO_BYTES && jni.isFile && jni.length() >= MIN_SO_BYTES
    }

    fun listInstalledModels(context: Context): List<InstalledLocalModel> {
        val dir = modelsDir(context)
        if (!dir.isDirectory) return emptyList()
        val out = ArrayList<InstalledLocalModel>()
        for (sub in dir.listFiles().orEmpty()) {
            if (!sub.isDirectory || sub.name.endsWith(".tmp") || sub.name.endsWith(".old") || sub.name.startsWith(".")) continue
            val det = LocalAsrModelDetector.detect(sub) ?: continue
            val bytes = StorageUsage.measure(sub).first
            out += InstalledLocalModel(
                id = sub.name,
                dir = sub,
                archLabel = det.archLabel,
                streaming = det is DetectedLocalModel.Streaming,
                bytes = bytes,
            )
        }
        return out.sortedBy { it.id }
    }

    fun resolveModelDir(context: Context, modelId: String): File? {
        val clean = sanitizeId(modelId)
        if (clean.isEmpty()) return null
        val dir = File(modelsDir(context), clean)
        return if (dir.isDirectory && LocalAsrModelDetector.detect(dir) != null) dir else null
    }

    /** 检查离线引擎与指定模型是否同时就绪；null = 可直接识别，非 null = 可读原因。 */
    fun checkReady(context: Context, modelId: String): String? {
        if (pickSupportedAbi() == null) return "当前设备 CPU 架构暂不支持离线推理引擎"
        if (!isRuntimeInstalled(context)) return "未安装离线语音引擎，请先在「语音转为文字」页下载或导入引擎"
        val installed = listInstalledModels(context)
        if (installed.isEmpty()) return "未安装任何离线语音模型，请先下载开源模型或导入本地模型包"
        if (modelId.isBlank()) return "尚未选中离线语音模型，请在页面中选择已安装模型"
        if (resolveModelDir(context, modelId) == null) return "已选离线模型文件不完整或不存在，请重新选择或重新导入"
        return null
    }

    fun isReady(context: Context, modelId: String): Boolean = checkReady(context, modelId) == null

    /**
     * 按依赖拓扑顺序动态加载本机 `.so`（`libonnxruntime.so` → `libsherpa-onnx-jni.so`）。
     * 加载前强制置只读以通过 Android 14（targetSdk 34）动态代码加载安全检查。
     */
    @Synchronized
    fun ensureRuntimeLoaded(context: Context): String? {
        if (nativeLoaded) return null
        val dir = runtimeDir(context) ?: return "不支持当前设备架构"
        val ort = File(dir, LIB_ORT)
        val jni = File(dir, LIB_JNI)
        if (!ort.isFile || !jni.isFile) return "离线语音引擎未安装"
        return try {
            if (ort.canWrite()) ort.setReadOnly()
            if (jni.canWrite()) jni.setReadOnly()
            System.load(ort.absolutePath)
            System.load(jni.absolutePath)
            nativeLoaded = true
            Diagnostics.i(TAG, "离线推理引擎已加载 abi=${dir.name} ver=$RUNTIME_VERSION")
            null
        } catch (t: Throwable) {
            Diagnostics.e(TAG, "加载离线推理引擎失败: ${t.javaClass.simpleName} ${t.message}", t)
            "离线引擎加载失败：${SpeechErrorText.scrub(t.message) ?: t.javaClass.simpleName}"
        }
    }

    fun deleteModel(context: Context, modelId: String): Boolean = withInstallLock {
        val clean = sanitizeId(modelId)
        if (clean.isEmpty()) return@withInstallLock false
        val target = File(modelsDir(context), clean)
        val ok = target.exists() && deleteRecursivelySafe(target)
        if (ok) modelEpochCounter.incrementAndGet()
        ok
    }

    fun deleteRuntime(context: Context): Boolean = withInstallLock {
        val dir = runtimeDir(context) ?: return@withInstallLock false
        dir.exists() && deleteRecursivelySafe(dir)
    }

    /** 校验自定义下载 URL：只放行 https（以及本机/局域网调试用的 http）。 */
    fun validateDownloadUrl(raw: String): Result<String> {
        val u = raw.trim()
        if (u.isEmpty()) return Result.failure(IllegalArgumentException("下载地址不能为空"))
        val parsed = u.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("下载地址格式无效"))
        if (parsed.scheme == "http" && !isPrivateOrLocalHost(parsed.host)) {
            return Result.failure(IllegalArgumentException("公网地址仅支持 https://（局域网地址允许 http://）"))
        }
        return Result.success(parsed.toString())
    }

    private fun isPrivateOrLocalHost(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT).trim('[', ']')
        if (h == "localhost" || h == "127.0.0.1" || h == "::1" || h.endsWith(".local")) return true
        val parts = h.split('.')
        if (parts.size == 4) {
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            val c = parts[2].toIntOrNull() ?: return false
            val d = parts[3].toIntOrNull() ?: return false
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
            if (a == 10 || a == 127) return true
            if (a == 192 && b == 168) return true
            if (a == 172 && b in 16..31) return true
        }
        return false
    }

    fun sanitizeId(raw: String): String {
        val noQuery = raw.trim().substringBefore('?').substringBefore('#')
        val base = noQuery
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .removeSuffix(".tar.bz2")
            .removeSuffix(".tar.gz")
            .removeSuffix(".tgz")
            .removeSuffix(".tar")
            .removeSuffix(".zip")
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_', '-')
        return base.take(80)
    }

    /**
     * 一键下载当前 ABI 所需的离线推理运行库（优先通过 HTTP Range 仅拉取 2 个 `.so`，约 10.7MB）。
     */
    fun downloadRuntime(
        context: Context,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
    ): Result<Unit> = withInstallLock {
        val abi = pickSupportedAbi() ?: return@withInstallLock Result.failure(IOException("不支持当前设备 CPU 架构"))
        val destDir = runtimeDir(context, abi) ?: return@withInstallLock Result.failure(IOException("无法确定运行库目录"))
        var lastError: Throwable? = null
        for ((idx, url) in RUNTIME_AAR_URLS.withIndex()) {
            if (isCancelled()) return@withInstallLock Result.failure(IOException("已取消"))
            onProgress("正在连接镜像 ${idx + 1}/${RUNTIME_AAR_URLS.size}（$abi）…")
            val r = runCatching {
                downloadAbiViaHttpRange(url, abi, destDir, isCancelled, onProgress)
            }
            if (r.isSuccess) {
                File(destDir, "version.txt").writeText(RUNTIME_VERSION)
                return@withInstallLock Result.success(Unit)
            }
            val ex = r.exceptionOrNull()
            if (isCancelled()) return@withInstallLock Result.failure(IOException("已取消"))
            Diagnostics.w(TAG, "Range 拉取运行库失败(mirror=${idx + 1}): ${ex?.message}")
            // Range 不支持时回退到整包流式解压
            if (ex is RangeNotSupportedException) {
                val fb = runCatching {
                    val req = Request.Builder().url(url).header("User-Agent", "JinnIME/1.0").build()
                    executeCall(req, isCancelled) { resp ->
                        if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                        val body = resp.body ?: throw IOException("空响应体")
                        extractRuntimeFromZipStream(body.byteStream(), abi, destDir, isCancelled, onProgress)
                    }
                }
                if (fb.isSuccess) {
                    File(destDir, "version.txt").writeText(RUNTIME_VERSION)
                    return@withInstallLock Result.success(Unit)
                }
                lastError = fb.exceptionOrNull()
            } else {
                lastError = ex
            }
        }
        Result.failure(lastError ?: IOException("下载运行库失败"))
    }

    /** 从本地 `.aar` 或 `.zip` 导入当前 ABI 的运行库 `.so`。 */
    fun importRuntimeArchive(
        context: Context,
        inputStream: InputStream,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
    ): Result<Unit> = withInstallLock {
        val abi = pickSupportedAbi() ?: return@withInstallLock Result.failure(IOException("不支持当前设备 CPU 架构"))
        val destDir = runtimeDir(context, abi) ?: return@withInstallLock Result.failure(IOException("无法确定运行库目录"))
        runCatching {
            extractRuntimeFromZipStream(inputStream, abi, destDir, isCancelled, onProgress)
            File(destDir, "version.txt").writeText("local")
        }
    }

    /** 从网络 URL 列表下载并解压开源模型包（支持 `.tar.bz2` / `.tar.gz` / `.zip`）。 */
    fun downloadModel(
        context: Context,
        modelId: String,
        urls: List<String>,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
        sha256: String? = null,
        expectedBytes: Long = 0L,
    ): Result<InstalledLocalModel> = withInstallLock {
        val cleanId = sanitizeId(modelId).ifEmpty { "model_${System.currentTimeMillis()}" }
        val dir = modelsDir(context).apply { mkdirs() }
        val part = File(dir, cleanId + MODEL_PART_SUFFIX)
        // 空间检查提到镜像循环之外只检一次，并扣除已有 .part 占用的空间，避免续传大包时误报不足
        runCatching { ensureDownloadSpace(context, expectedBytes, part) }.onFailure {
            return@withInstallLock Result.failure(it)
        }
        var lastError: Throwable? = null
        for ((idx, url) in urls.withIndex()) {
            if (isCancelled()) return@withInstallLock Result.failure(IOException("已取消"))
            // 单个源地址非法不该掐掉整单：跳过它，让后面的镜像仍有机会。
            val safeUrl = validateDownloadUrl(url).getOrElse {
                lastError = it
                Diagnostics.w(TAG, "下载源非法(src=${idx + 1}): ${it.message}")
                null
            } ?: continue
            onProgress("正在下载模型（源 ${idx + 1}/${urls.size}）…")
            var verifiedExtractError: Throwable? = null
            val r = runCatching {
                fetchToPart(safeUrl, part, expectedBytes, sha256, isCancelled, onProgress) { totalSize ->
                    if (expectedBytes <= 0L) ensureDownloadSpace(context, totalSize, part)
                }
                if (isCancelled()) throw IOException("已取消")
                try {
                    part.inputStream().use { input ->
                        extractAndInstallModel(context, cleanId, input, isCancelled, onProgress)
                    }
                } catch (t: Throwable) {
                    if (sha256.isNullOrBlank()) {
                        // 无校验和的自定义源若解压失败（例如下到了 HTML 错误页），丢弃脏 .part 避免下次误续传
                        if (!isCancelled()) part.delete()
                    } else if (!isCancelled()) {
                        // 预设归档已通过 SHA-256 验真，保留 .part 并中止镜像重试（避免下一源退 200 重下）
                        verifiedExtractError = t
                    }
                    throw t
                }
            }
            if (r.isSuccess) {
                part.delete()
                return@withInstallLock r
            }
            if (isCancelled()) return@withInstallLock Result.failure(IOException("已取消"))
            verifiedExtractError?.let { return@withInstallLock Result.failure(it) }
            lastError = r.exceptionOrNull()
            Diagnostics.w(TAG, "下载模型失败(src=${idx + 1}): ${lastError?.message}")
        }
        Result.failure(lastError ?: IOException("下载模型失败"))
    }

    /** 下载前按「归档 × 3 − 已有 .part」估算所需剩余空间；取不到可用空间时不拦。 */
    private fun ensureDownloadSpace(context: Context, expectedBytes: Long, part: File) {
        if (expectedBytes <= 0) return
        val free = StorageUsage.freeBytes(context)
        if (free <= 0) return
        val existing = if (part.isFile) part.length() else 0L
        val need = if (expectedBytes > Long.MAX_VALUE / 3L) {
            Long.MAX_VALUE
        } else {
            (expectedBytes * 3L - existing).coerceAtLeast(0L)
        }
        if (free < need) {
            throw IOException("存储空间不足：需约 ${formatMb(need)}，可用 ${formatMb(free)}")
        }
    }

    /** 把归档落到 `.part` 并续传；成功返回时文件已通过长度与 SHA-256 校验。 */
    private fun fetchToPart(
        url: String,
        part: File,
        expectedBytes: Long,
        sha256: String?,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
        checkKnownSpace: (Long) -> Unit = {},
    ) {
        val done = if (part.isFile) part.length() else 0L
        var expectedForCheck = 0L
        val builder = Request.Builder().url(url).header("User-Agent", "JinnIME/1.0")
        if (done > 0) builder.header("Range", "bytes=$done-")
        executeCall(builder.build(), isCancelled) { resp ->
            when {
                resp.code == 416 -> {
                    val all = contentRangeTotal(resp.header("Content-Range"))
                    if (all > 0 && done == all) {
                        expectedForCheck = all
                    } else if (all <= 0 && !sha256.isNullOrBlank() && done > 0) {
                        // 部分代理在 416 时不带 Content-Range；保留给下方 SHA-256 校验判定是否已完整
                    } else {
                        part.delete()
                        throw IOException("服务端拒绝续传（416）")
                    }
                }
                resp.code == 206 || resp.code == 200 -> {
                    val body = resp.body ?: throw IOException("空响应体")
                    val offset: Long
                    val total: Long
                    if (resp.code == 206) {
                        val range = contentRange(resp.header("Content-Range"))
                            ?: throw IOException("续传响应缺少 Content-Range")
                        // 206 起点不符多半是代理异常而非本地 .part 损坏，保留 .part 供下一镜像续传
                        if (range.first != done) throw IOException("续传起点不匹配")
                        offset = done
                        total = range.second
                        expectedForCheck = range.second
                        if (expectedForCheck > 0) checkKnownSpace(expectedForCheck)
                    } else {
                        val ctype = resp.header("Content-Type")?.lowercase()?.trim().orEmpty()
                        if (ctype.startsWith("text/") || ctype.startsWith("application/xhtml") || ctype.startsWith("application/json")) {
                            throw IOException("镜像返回异常页面")
                        }
                        val known = body.contentLength()
                        total = known.takeIf { it > 0 } ?: expectedBytes
                        expectedForCheck = known.takeIf { it > 0 } ?: 0L
                        if (expectedForCheck > 0) checkKnownSpace(expectedForCheck)
                        if (done > 0) part.delete()
                        offset = 0L
                    }
                    val base = offset
                    val all = total
                    val counting = ProgressInputStream(body.byteStream(), all, isCancelled) { got, _ ->
                        val written = base + got
                        onProgress(
                            if (all > 0) {
                                val pct = ((written * 100L) / all).coerceIn(0, 100)
                                "下载中 ${formatMb(written)} / ${formatMb(all)}（$pct%）"
                            } else {
                                "下载中 ${formatMb(written)}…"
                            },
                        )
                    }
                    FileOutputStream(part, offset > 0).use { out -> counting.copyTo(out, 64 * 1024) }
                }
                else -> throw IOException("HTTP ${resp.code}")
            }
        }
        // 只拿服务端给出的长度做完整性判据：超长说明文件已脏直接丢弃；偏短则保留供下一源断点续传
        val actualLen = part.length()
        if (expectedForCheck > 0 && actualLen != expectedForCheck) {
            if (actualLen > expectedForCheck) part.delete()
            throw IOException("下载不完整（$actualLen/$expectedForCheck 字节）")
        }
        if (!sha256.isNullOrBlank()) {
            if (isCancelled()) throw IOException("已取消")
            onProgress("正在校验文件…")
            val actual = sha256OfCancellable(part, isCancelled)
            if (!actual.equals(sha256, ignoreCase = true)) {
                part.delete()
                throw IOException("校验失败（文件损坏或被替换），已丢弃")
            }
        }
    }

    private fun sha256OfCancellable(file: File, isCancelled: () -> Boolean): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                if (isCancelled()) throw IOException("已取消")
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    private fun contentRangeTotal(header: String?): Long =
        header?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1L

    private val CONTENT_RANGE_REGEX = Regex("""(?i)^bytes\s+(\d+)-(\d+)/(\d+)$""")

    /** 解析 `bytes START-END/TOTAL` → (起点, 总长)，严格校核范围合法性。 */
    internal fun contentRange(header: String?): Pair<Long, Long>? {
        val m = CONTENT_RANGE_REGEX.matchEntire(header?.trim().orEmpty()) ?: return null
        val start = m.groupValues[1].toLongOrNull() ?: return null
        val end = m.groupValues[2].toLongOrNull() ?: return null
        val total = m.groupValues[3].toLongOrNull() ?: return null
        if (start < 0 || total <= 0 || end < start || end >= total) return null
        return start to total
    }

    /** 从本地文件流导入模型包（支持 `.tar.bz2` / `.tar.gz` / `.tar` / `.zip`）。 */
    fun importModelArchive(
        context: Context,
        displayName: String,
        inputStream: InputStream,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
    ): Result<InstalledLocalModel> = withInstallLock {
        val id = sanitizeId(displayName).ifEmpty { "custom_${System.currentTimeMillis()}" }
        runCatching {
            extractAndInstallModel(context, id, inputStream, isCancelled, onProgress)
        }
    }

    // ── HTTP Range 选择性提取 `.aar` 中的目标 ABI `.so` ──

    private class RangeNotSupportedException(msg: String) : IOException(msg)

    internal data class RemoteZipEntry(
        val name: String,
        val method: Int,
        val crc32: Long,
        val compSize: Long,
        val uncompSize: Long,
        val localHeaderOffset: Long,
    )

    private fun downloadAbiViaHttpRange(
        url: String,
        abi: String,
        destDir: File,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
    ) {
        val probeReq = Request.Builder()
            .url(url)
            .header("User-Agent", "JinnIME/1.0")
            .header("Range", "bytes=0-0")
            .build()
        val totalLen = executeCall(probeReq, isCancelled) { resp ->
            if (resp.code != 206) throw RangeNotSupportedException("HTTP ${resp.code}")
            val cr = resp.header("Content-Range").orEmpty()
            cr.substringAfterLast('/').toLongOrNull()
                ?: throw RangeNotSupportedException("缺少 Content-Range")
        }
        if (isCancelled()) throw IOException("已取消")

        val tailSize = minOf(65536L, totalLen)
        val tailStart = totalLen - tailSize
        val tailReq = Request.Builder()
            .url(url)
            .header("User-Agent", "JinnIME/1.0")
            .header("Range", "bytes=$tailStart-${totalLen - 1}")
            .build()
        val tail = executeCall(tailReq, isCancelled) { resp ->
            if (resp.code != 206) throw RangeNotSupportedException("尾段 Range 失败 HTTP ${resp.code}")
            resp.body?.bytes() ?: throw IOException("尾段为空")
        }
        if (tail.size.toLong() != tailSize) {
            throw RangeNotSupportedException("尾段长度不匹配 ${tail.size}/$tailSize")
        }

        val entries = parseZipCentralDirectory(tail, tailStart)
        val wanted = listOf("jni/$abi/$LIB_ORT", "jni/$abi/$LIB_JNI")
        val found = wanted.map { path ->
            entries[path] ?: throw IOException("引擎包缺少 $path")
        }

        val tmpDir = File(destDir.parentFile, "${destDir.name}.tmp")
        deleteRecursivelySafe(tmpDir)
        if (!tmpDir.mkdirs()) throw IOException("无法创建临时目录")

        try {
            val totalComp = found.sumOf { it.compSize }
            var doneComp = 0L
            for (entry in found) {
                if (isCancelled()) throw IOException("已取消")
                val fileName = entry.name.substringAfterLast('/')
                val rangeEnd = minOf(totalLen - 1, entry.localHeaderOffset + 30 + 512 + entry.compSize)
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "JinnIME/1.0")
                    .header("Range", "bytes=${entry.localHeaderOffset}-$rangeEnd")
                    .build()
                executeCall(req, isCancelled) { resp ->
                    if (resp.code != 206) throw RangeNotSupportedException("分段下载失败 HTTP ${resp.code}")
                    val raw = resp.body?.byteStream() ?: throw IOException("响应体为空")
                    val hdr = ByteArray(30)
                    readFully(raw, hdr)
                    val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                    if (bb.int != 0x04034b50) throw IOException("ZIP 本地头损坏")
                    val nameLen = bb.getShort(26).toInt() and 0xFFFF
                    val extraLen = bb.getShort(28).toInt() and 0xFFFF
                    if (nameLen + extraLen > 512) {
                        throw RangeNotSupportedException("ZIP 本地扩展头超窗 ${nameLen + extraLen}")
                    }
                    skipFully(raw, (nameLen + extraLen).toLong())

                    val outFile = File(tmpDir, fileName)
                    val baseDone = doneComp
                    val counted = ProgressInputStream(
                        LimitedInputStream(raw, entry.compSize),
                        entry.compSize,
                        isCancelled,
                    ) { d, _ ->
                        val sum = baseDone + d
                        val pct = if (totalComp > 0) ((sum * 100L) / totalComp).coerceIn(0, 100) else 0L
                        onProgress("下载离线引擎 ${formatMb(sum)} / ${formatMb(totalComp)}（$pct%）")
                    }
                    inflateEntryToFile(counted, entry, outFile, isCancelled)
                    doneComp += entry.compSize
                }
            }
            commitRuntimeDir(tmpDir, destDir)
        } finally {
            deleteRecursivelySafe(tmpDir)
        }
    }

    internal fun parseZipCentralDirectory(tail: ByteArray, tailStartOffset: Long): Map<String, RemoteZipEntry> {
        val bb = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        var eocd = -1
        for (i in tail.size - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
            ) {
                val commentLen = bb.getShort(i + 20).toInt() and 0xFFFF
                if (i + 22 + commentLen == tail.size) {
                    eocd = i
                    break
                }
            }
        }
        if (eocd < 0) throw RangeNotSupportedException("未找到 ZIP EOCD 记录")
        val totalEntries = bb.getShort(eocd + 10).toInt() and 0xFFFF
        val cdOffset = bb.getInt(eocd + 16).toLong() and 0xFFFFFFFFL
        var pos = (cdOffset - tailStartOffset).toInt()
        if (pos < 0 || pos >= tail.size) throw RangeNotSupportedException("ZIP 中央目录超出尾段窗口")

        val out = HashMap<String, RemoteZipEntry>(totalEntries * 2)
        for (idx in 0 until totalEntries) {
            if (pos + 46 > tail.size) break
            if (bb.getInt(pos) != 0x02014b50) break
            val method = bb.getShort(pos + 10).toInt() and 0xFFFF
            val crc = bb.getInt(pos + 16).toLong() and 0xFFFFFFFFL
            val compSize = bb.getInt(pos + 20).toLong() and 0xFFFFFFFFL
            val uncompSize = bb.getInt(pos + 24).toLong() and 0xFFFFFFFFL
            val nameLen = bb.getShort(pos + 28).toInt() and 0xFFFF
            val extraLen = bb.getShort(pos + 30).toInt() and 0xFFFF
            val commentLen = bb.getShort(pos + 32).toInt() and 0xFFFF
            val lhOff = bb.getInt(pos + 42).toLong() and 0xFFFFFFFFL
            if (pos + 46 + nameLen > tail.size) break
            val name = String(tail, pos + 46, nameLen, Charsets.UTF_8)
            out[name] = RemoteZipEntry(name, method, crc, compSize, uncompSize, lhOff)
            pos += 46 + nameLen + extraLen + commentLen
        }
        return out
    }

    private fun inflateEntryToFile(
        src: InputStream,
        entry: RemoteZipEntry,
        outFile: File,
        isCancelled: () -> Boolean,
    ) {
        val crc = CRC32()
        var written = 0L
        val first4 = ByteArray(4)
        var first4Filled = 0
        FileOutputStream(outFile).use { fos ->
            if (entry.method == 0) {
                val buf = ByteArray(32 * 1024)
                while (true) {
                    if (isCancelled()) throw IOException("已取消")
                    val n = src.read(buf)
                    if (n <= 0) break
                    if (first4Filled < 4) {
                        val take = minOf(4 - first4Filled, n)
                        System.arraycopy(buf, 0, first4, first4Filled, take)
                        first4Filled += take
                    }
                    crc.update(buf, 0, n)
                    fos.write(buf, 0, n)
                    written += n
                }
            } else if (entry.method == 8) {
                val inflater = Inflater(true)
                try {
                    val inBuf = ByteArray(32 * 1024)
                    val outBuf = ByteArray(64 * 1024)
                    while (!inflater.finished()) {
                        if (isCancelled()) throw IOException("已取消")
                        if (inflater.needsInput()) {
                            val n = src.read(inBuf)
                            if (n <= 0) break
                            inflater.setInput(inBuf, 0, n)
                        }
                        val k = inflater.inflate(outBuf)
                        if (k > 0) {
                            if (first4Filled < 4) {
                                val take = minOf(4 - first4Filled, k)
                                System.arraycopy(outBuf, 0, first4, first4Filled, take)
                                first4Filled += take
                            }
                            crc.update(outBuf, 0, k)
                            fos.write(outBuf, 0, k)
                            written += k
                        } else if (inflater.needsDictionary()) {
                            throw IOException("不支持加密 ZIP")
                        }
                    }
                } finally {
                    inflater.end()
                }
            } else {
                throw IOException("不支持的 ZIP 压缩方式: ${entry.method}")
            }
        }
        if (written != entry.uncompSize) throw IOException("文件体积校验失败（$written != ${entry.uncompSize}）")
        if (crc.value != entry.crc32) throw IOException("文件 CRC32 校验失败")
        verifyElfHeader(first4, outFile.name)
    }

    private fun extractRuntimeFromZipStream(
        input: InputStream,
        abi: String,
        destDir: File,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
    ) {
        val tmpDir = File(destDir.parentFile, "${destDir.name}.tmp")
        tmpDir.deleteRecursively()
        if (!tmpDir.mkdirs()) throw IOException("无法创建临时目录")
        try {
            val wantedSuffixes = setOf("jni/$abi/$LIB_ORT", "jni/$abi/$LIB_JNI", LIB_ORT, LIB_JNI)
            var foundOrt = false
            var foundJni = false
            ZipInputStream(BufferedInputStream(input, 64 * 1024)).use { zis ->
                while (true) {
                    if (isCancelled()) throw IOException("已取消")
                    val entry = zis.nextEntry ?: break
                    val norm = entry.name.replace('\\', '/').trimStart('/')
                    if (!entry.isDirectory && (norm in wantedSuffixes || norm.endsWith("/$abi/$LIB_ORT") || norm.endsWith("/$abi/$LIB_JNI"))) {
                        val fileName = norm.substringAfterLast('/')
                        // 若已精确命中 jni/<abi>/ 则不覆盖
                        val outFile = File(tmpDir, fileName)
                        if (!outFile.exists() || "/$abi/" in norm) {
                            onProgress("正在解压 $fileName…")
                            val first4 = copyStreamCheckingElf(zis, outFile, isCancelled)
                            verifyElfHeader(first4, fileName)
                            if (fileName == LIB_ORT) foundOrt = true
                            if (fileName == LIB_JNI) foundJni = true
                        }
                    }
                    zis.closeEntry()
                }
            }
            if (!foundOrt || !foundJni) {
                throw IOException("安装包中未找到 $abi 架构的 $LIB_ORT 与 $LIB_JNI")
            }
            commitRuntimeDir(tmpDir, destDir)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun commitRuntimeDir(tmpDir: File, destDir: File) {
        val ort = File(tmpDir, LIB_ORT)
        val jni = File(tmpDir, LIB_JNI)
        if (!ort.isFile || !jni.isFile || ort.length() < MIN_SO_BYTES || jni.length() < MIN_SO_BYTES) {
            throw IOException("运行库文件不完整")
        }
        ort.setReadOnly()
        jni.setReadOnly()
        destDir.parentFile?.mkdirs()
        replaceDirAtomically(tmpDir, destDir) { src, dst ->
            dst.mkdirs()
            File(src, LIB_ORT).copyTo(File(dst, LIB_ORT), overwrite = true).setReadOnly()
            File(src, LIB_JNI).copyTo(File(dst, LIB_JNI), overwrite = true).setReadOnly()
        }
        File(destDir, LIB_ORT).setReadOnly()
        File(destDir, LIB_JNI).setReadOnly()
    }

    private fun replaceDirAtomically(srcDir: File, destDir: File, copyFallback: (File, File) -> Unit) {
        val backupDir = File(destDir.parentFile, "${destDir.name}.old")
        deleteRecursivelySafe(backupDir)
        val hadExisting = destDir.exists()
        if (hadExisting && !destDir.renameTo(backupDir)) {
            deleteRecursivelySafe(destDir)
        }
        try {
            if (!srcDir.renameTo(destDir)) {
                copyFallback(srcDir, destDir)
            }
            if (backupDir.exists()) deleteRecursivelySafe(backupDir)
        } catch (t: Throwable) {
            deleteRecursivelySafe(destDir)
            if (backupDir.exists()) backupDir.renameTo(destDir)
            throw t
        }
    }

    // ── 模型包解压（自动识别 .zip / .tar.bz2 / .tar.gz / .tar） ──

    private fun readUpTo(src: InputStream, buf: ByteArray): Int {
        var off = 0
        while (off < buf.size) {
            val n = src.read(buf, off, buf.size - off)
            if (n < 0) break
            off += n
        }
        return off
    }

    internal fun extractAndInstallModel(
        context: Context,
        modelId: String,
        inputStream: InputStream,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
    ): InstalledLocalModel {
        val parent = modelsDir(context)
        parent.mkdirs()
        val tmpDir = File(parent, "$modelId.tmp")
        deleteRecursivelySafe(tmpDir)
        if (!tmpDir.mkdirs()) throw IOException("无法创建模型临时目录")

        try {
            val bis = BufferedInputStream(inputStream, 64 * 1024)
            bis.mark(8)
            val magic = ByteArray(4)
            val readMagic = readUpTo(bis, magic)
            bis.reset()
            if (readMagic < 2) throw IOException("文件为空或已损坏")

            val isZip = magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte()
            val isBz2 = readMagic >= 3 && magic[0] == 'B'.code.toByte() && magic[1] == 'Z'.code.toByte() && magic[2] == 'h'.code.toByte()
            val isGz = magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte()

            if (isZip) {
                extractZip(bis, tmpDir, isCancelled, onProgress)
            } else {
                val tarSource: InputStream = when {
                    isBz2 -> BZip2CompressorInputStream(bis, true)
                    isGz -> GZIPInputStream(bis)
                    else -> bis
                }
                extractTar(tarSource, tmpDir, isCancelled, onProgress)
            }

            // 如果解压后只有单个顶层子目录，将其提升为模型根，并保留原始目录名提示（避免改名成 custom_* 后丢失架构特征）
            val children = tmpDir.listFiles().orEmpty().filterNot { it.name.startsWith(".") }
            val effectiveSrc = if (children.size == 1 && children[0].isDirectory) children[0] else tmpDir
            val detected = LocalAsrModelDetector.detect(effectiveSrc)
                ?: throw IOException("压缩包内未识别到有效的 Sherpa-ONNX 模型文件（缺少 tokens.txt 或 .onnx/.ort）")
            if (effectiveSrc !== tmpDir) {
                runCatching { File(effectiveSrc, ARCH_HINT_FILE).writeText(effectiveSrc.name, Charsets.UTF_8) }
            }

            val finalDir = File(parent, modelId)
            replaceDirAtomically(effectiveSrc, finalDir) { src, dst ->
                src.copyRecursively(dst, overwrite = true)
            }
            modelEpochCounter.incrementAndGet()
            val bytes = StorageUsage.measure(finalDir).first
            return InstalledLocalModel(
                id = modelId,
                dir = finalDir,
                archLabel = detected.archLabel,
                streaming = detected is DetectedLocalModel.Streaming,
                bytes = bytes,
            )
        } finally {
            deleteRecursivelySafe(tmpDir)
        }
    }

    private fun extractZip(
        src: InputStream,
        destRoot: File,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
    ) {
        val rootCanonical = destRoot.canonicalPath + File.separator
        var fileCount = 0
        ZipInputStream(src).use { zis ->
            while (true) {
                if (isCancelled()) throw IOException("已取消")
                val entry = zis.nextEntry ?: break
                val cleanName = entry.name.replace('\\', '/').trimStart('/')
                if (cleanName.isNotEmpty() && !entry.isDirectory) {
                    fileCount++
                    if (fileCount > MAX_ARCHIVE_FILES) throw IOException("压缩包文件数超过上限")
                    val out = File(destRoot, cleanName)
                    if (!out.canonicalPath.startsWith(rootCanonical)) throw IOException("非法压缩包路径：$cleanName")
                    out.parentFile?.mkdirs()
                    onProgress("正在解压 ${out.name}…")
                    copyStream(zis, out, isCancelled)
                }
                zis.closeEntry()
            }
        }
    }

    private fun extractTar(
        src: InputStream,
        destRoot: File,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit,
    ) {
        val rootCanonical = destRoot.canonicalPath + File.separator
        var fileCount = 0
        TarArchiveInputStream(src).use { tis ->
            while (true) {
                if (isCancelled()) throw IOException("已取消")
                val entry = tis.nextTarEntry ?: break
                val cleanName = entry.name.replace('\\', '/').trimStart('/', '.')
                if (cleanName.isNotEmpty() && entry.isFile) {
                    fileCount++
                    if (fileCount > MAX_ARCHIVE_FILES) throw IOException("压缩包文件数超过上限")
                    val out = File(destRoot, cleanName)
                    if (!out.canonicalPath.startsWith(rootCanonical)) throw IOException("非法压缩包路径：$cleanName")
                    out.parentFile?.mkdirs()
                    onProgress("正在解压 ${out.name}…")
                    copyStream(tis, out, isCancelled)
                }
            }
        }
    }

    private fun copyStream(src: InputStream, out: File, isCancelled: () -> Boolean) {
        val buf = ByteArray(64 * 1024)
        FileOutputStream(out).use { fos ->
            while (true) {
                if (isCancelled()) throw IOException("已取消")
                val n = src.read(buf)
                if (n <= 0) break
                fos.write(buf, 0, n)
            }
        }
    }

    private fun copyStreamCheckingElf(src: InputStream, out: File, isCancelled: () -> Boolean): ByteArray {
        val buf = ByteArray(64 * 1024)
        val first4 = ByteArray(4)
        var filled = 0
        FileOutputStream(out).use { fos ->
            while (true) {
                if (isCancelled()) throw IOException("已取消")
                val n = src.read(buf)
                if (n <= 0) break
                if (filled < 4) {
                    val take = minOf(4 - filled, n)
                    System.arraycopy(buf, 0, first4, filled, take)
                    filled += take
                }
                fos.write(buf, 0, n)
            }
        }
        return first4
    }

    private fun verifyElfHeader(first4: ByteArray, name: String) {
        if (first4.size < 4 || first4[0] != 0x7F.toByte() || first4[1] != 'E'.code.toByte() ||
            first4[2] != 'L'.code.toByte() || first4[3] != 'F'.code.toByte()
        ) {
            throw IOException("$name 不是有效的原生 ELF 动态库")
        }
    }

    private fun readFully(src: InputStream, dst: ByteArray) {
        var off = 0
        while (off < dst.size) {
            val n = src.read(dst, off, dst.size - off)
            if (n <= 0) throw IOException("意外的流结尾")
            off += n
        }
    }

    private fun skipFully(src: InputStream, count: Long) {
        var rem = count
        val buf = ByteArray(1024)
        while (rem > 0) {
            val n = src.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
            if (n <= 0) throw IOException("意外的流结尾")
            rem -= n
        }
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))

    private class LimitedInputStream(
        private val inner: InputStream,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = inner.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val ask = minOf(len.toLong(), remaining).toInt()
            val n = inner.read(b, off, ask)
            if (n > 0) remaining -= n
            return n
        }
    }

    private class ProgressInputStream(
        private val inner: InputStream,
        private val total: Long,
        private val isCancelled: () -> Boolean,
        private val onUpdate: (Long, Long) -> Unit,
    ) : InputStream() {
        private var readBytes = 0L
        private var lastReportMs = 0L

        override fun read(): Int {
            if (isCancelled()) throw IOException("已取消")
            val b = inner.read()
            if (b >= 0) report(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (isCancelled()) throw IOException("已取消")
            val n = inner.read(b, off, len)
            if (n > 0) report(n.toLong())
            return n
        }

        private fun report(delta: Long) {
            readBytes += delta
            val now = System.currentTimeMillis()
            if (now - lastReportMs >= 250L) {
                lastReportMs = now
                onUpdate(readBytes, total)
            }
        }
    }
}
