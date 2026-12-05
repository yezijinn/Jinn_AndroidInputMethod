package com.jinn.inputmethod

/**
 * 已接入语音识别服务的官方文档目录项（纯数据，不发请求）。
 *
 * 仅收录本输入法**实际已接入**的识别后端，不再保留未接入的云服务条目。
 */
internal data class VoiceApiProvider(
    /** 稳定小写标识（日志与测试用，不显示） */
    val id: String,
    /** 显示名 */
    val name: String,
    /** 分类，取值必须是 [VoiceProviders.CATEGORIES] 里的某一个 */
    val category: String,
    /** 官方文档（https） */
    val docUrl: String,
    /** 特点（简短一行） */
    val note: String,
)

/**
 * 已接入语音服务的官方文档目录（按「本地与自建 / 国内云 / 国际与兼容」三类归组）。
 */
internal object VoiceProviders {

    /** 本地与自建 */
    const val CAT_SELF = "本地与自建"

    /** 国内云 */
    const val CAT_CN = "国内云"

    /** 国际与兼容 */
    const val CAT_INTL = "国际与兼容"

    /** 页面渲染顺序 */
    val CATEGORIES = listOf(CAT_SELF, CAT_CN, CAT_INTL)

    val ALL: List<VoiceApiProvider> = listOf(
        VoiceApiProvider(
            "sherpa_onnx", "Sherpa-ONNX 离线模型", CAT_SELF,
            "https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models",
            "本机离线，免网络免密钥",
        ),
        VoiceApiProvider(
            "capswriter", "CapsWriter Offline", CAT_SELF,
            "https://github.com/HaujetZhao/CapsWriter-Offline",
            "自建 NAS 服务端协议",
        ),
        VoiceApiProvider(
            "xfyun_iat", "讯飞听写", CAT_CN,
            "https://www.xfyun.cn/doc/asr/voicedictation/API.html",
            "流式听写，中文与方言强",
        ),
        VoiceApiProvider(
            "dashscope_asr", "阿里云百炼", CAT_CN,
            "https://help.aliyun.com/zh/model-studio/asr-model",
            "Paraformer 实时流式",
        ),
        VoiceApiProvider(
            "tencent_asr", "腾讯云一句话识别", CAT_CN,
            "https://cloud.tencent.com/document/product/1093",
            "60 秒短语音，方言丰富",
        ),
        VoiceApiProvider(
            "baidu_speech", "百度短语音", CAT_CN,
            "https://cloud.baidu.com/doc/SPEECH/index.html",
            "标准版普通话 / 方言",
        ),
        VoiceApiProvider(
            "openai_transcribe", "OpenAI 兼容接口", CAT_INTL,
            "https://developers.openai.com/api/docs/guides/speech-to-text",
            "兼容 OpenAI / Groq / 硅基流动",
        ),
        VoiceApiProvider(
            "azure_speech", "Azure 语音识别", CAT_INTL,
            "https://learn.microsoft.com/en-us/azure/ai-services/speech-service/index-speech-to-text",
            "短音频 REST 识别",
        ),
        VoiceApiProvider(
            "deepgram", "Deepgram", CAT_INTL,
            "https://developers.deepgram.com/home",
            "Nova-3 低延迟转写",
        ),
    )
}
