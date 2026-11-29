package com.jinn.inputmethod

import android.content.ClipDescription
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-28 复审修复的护栏：复制选区的敏感标记、语音的密码框闸门、剪贴板图片上屏的输入框比对。
 *
 * 判据能落成纯函数的走行为测试；依赖 Android 运行时的接线（ClipData / EditorInfo 实例 /
 * 主线程回投）按本项目惯例用剥注释后的源码对拍钉住。
 */
class ReviewFixImeCoreTest {

    private val ime by lazy { TestSources.codeSource("JinnIme.kt") }

    private fun text(variation: Int = EditorInfo.TYPE_TEXT_VARIATION_NORMAL, flags: Int = 0): Int =
        EditorInfo.TYPE_CLASS_TEXT or variation or flags

    // ── ① 复制选区：敏感框打标记 ──

    @Test
    fun 敏感标记键与平台常量一致() {
        // 平台常量是内联字符串，编译期即代入，纯 JVM 下可直接比对
        assertEquals(ClipDescription.EXTRA_IS_SENSITIVE, InputFieldPrivacy.CLIP_EXTRA_IS_SENSITIVE)
    }

    @Test
    fun 口令框与不要个性化学习的框复制要打敏感标记() {
        assertTrue(InputFieldPrivacy.marksCopySensitive(text(EditorInfo.TYPE_TEXT_VARIATION_PASSWORD)))
        assertTrue(InputFieldPrivacy.marksCopySensitive(text(EditorInfo.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)))
        assertTrue(InputFieldPrivacy.marksCopySensitive(text(EditorInfo.TYPE_TEXT_VARIATION_WEB_PASSWORD)))
        assertTrue(
            InputFieldPrivacy.marksCopySensitive(
                EditorInfo.TYPE_CLASS_NUMBER or EditorInfo.TYPE_NUMBER_VARIATION_PASSWORD,
            ),
        )
        assertTrue(
            "宿主声明不要个性化学习",
            InputFieldPrivacy.marksCopySensitive(text(), EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING),
        )
        assertTrue(
            "拿不到 inputType 时只凭 imeOptions 也要打",
            InputFieldPrivacy.marksCopySensitive(null, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING),
        )
    }

    @Test
    fun 普通框与浏览器搜索框复制不打敏感标记() {
        assertFalse(InputFieldPrivacy.marksCopySensitive(text()))
        assertFalse("地址栏 0x11 不是口令框", InputFieldPrivacy.marksCopySensitive(text(EditorInfo.TYPE_TEXT_VARIATION_URI)))
        // Via 搜索框实测值：只带 NO_SUGGESTIONS，打了标记它复制的普通文字就进不了历史
        assertFalse(InputFieldPrivacy.marksCopySensitive(0x80001, 0x8000002))
        assertFalse(InputFieldPrivacy.marksCopySensitive(EditorInfo.TYPE_NULL))
        assertFalse(InputFieldPrivacy.marksCopySensitive(null))
    }

    @Test
    fun 复制选区在写剪贴板前按当前输入框打敏感标记() {
        val body = TestSources.blockAfter(ime, "private fun copySelection()")
        val judge = body.indexOf("InputFieldPrivacy.marksCopySensitive(field?.inputType, field?.imeOptions ?: 0)")
        val mark = body.indexOf("putBoolean(InputFieldPrivacy.CLIP_EXTRA_IS_SENSITIVE, true)")
        val write = body.indexOf("clipboardManager.setPrimaryClip(clip)")
        assertTrue("要按当前 EditorInfo 判敏感", judge >= 0)
        assertTrue("敏感时要写 extras 标记", mark > judge)
        assertTrue("标记必须在 setPrimaryClip 之前写上", write > mark)
        assertTrue("标记写在 ClipDescription 的 extras 上", "clip.description.extras" in body)
        assertFalse("密码框里仍允许复制（只打标记不拦截）", Regex("""if \(sensitive\)[^{]*return""").containsMatchIn(body))
    }

    // ── ② 语音：录音入口与结果落字都要过密码框闸门 ──

    @Test
    fun 录音唯一收口要拦密码框并给提示() {
        val body = TestSources.blockAfter(ime, "private fun startRecording")
        val guard = body.indexOf("InputFieldPrivacy.blocksTranslation(field?.inputType, field?.imeOptions ?: 0)")
        assertTrue("startRecording 要按当前 EditorInfo 现跑 blocksTranslation", guard >= 0)
        val toastAt = body.indexOf("toast(TEXT_VOICE_PRIVATE_FIELD)", guard)
        assertTrue("拒绝时要给与空格长按同一句提示", toastAt > guard)
        assertTrue("闸门必须在申请音频焦点 / 起任务之前", guard < body.indexOf("requestAudioFocus()"))
        assertTrue("闸门必须在 beginTask 之前", guard < body.indexOf("asr?.beginTask()"))
        assertFalse(
            "不得改用 suppressLearning（浏览器搜索框整类不能听写）",
            "InputFieldPrivacy.suppressLearning(" in body,
        )
    }

    @Test
    fun 识别结果落字前要复查敏感框() {
        val body = TestSources.blockAfter(ime, "private fun handleResult")
        val guard = body.indexOf("InputFieldPrivacy.blocksTranslation(field?.inputType, field?.imeOptions ?: 0)")
        assertTrue("handleResult 要复查当前输入框", guard >= 0)
        val composing = body.indexOf("connection.setComposingText(text, 1)")
        val commit = body.indexOf("connection.commitText(text, 1)")
        assertTrue("复查必须在预编辑回显之前", composing > guard)
        assertTrue("复查必须在最终提交之前", commit > guard)
        val branch = TestSources.blockAfter(body.substring(guard), "InputFieldPrivacy.blocksTranslation(")
        assertTrue("还在录时要停录作废（音频不再外发）", "stopRecording(commit = false)" in branch)
        assertTrue("等结果时要关采纳闸门", "asr?.cancelTask()" in branch)
        assertTrue("要清掉等待态", "awaitingResult = false" in branch && "ui.removeCallbacks(recognizeTimeout)" in branch)
        assertTrue("丢弃要出声", "toast(TEXT_VOICE_PRIVATE_FIELD)" in branch)
        assertTrue("丢弃后必须 return", "return" in branch)
    }

    // ── ③ 剪贴板图片上屏：比对点图时的输入框 ──

    @Test
    fun 输入框比对口径与图库一致() {
        assertTrue("同一个框", GalleryInsert.sameField("a#1#1#0", "a#1#1#0"))
        assertFalse("换了框", GalleryInsert.sameField("a#1#1#0", "a#2#1#0"))
        assertTrue("发起时取不到标识：放行", GalleryInsert.sameField(null, "a#1#1#0"))
        assertTrue("此刻取不到标识：放行", GalleryInsert.sameField("a#1#1#0", null))
        assertTrue(GalleryInsert.sameField(null, null))
    }

    @Test
    fun 剪贴板图片上屏要比对点图时的输入框() {
        val body = TestSources.blockAfter(ime, "private fun pasteClipboardImage(item: ClipboardDb.Item)")
        val capture = body.indexOf("val fieldKey = GalleryInsert.galleryFieldKeyOf(currentInputEditorInfo)")
        val async = body.indexOf("BackgroundIo.runLong")
        assertTrue("标识必须在点图那一刻（进后台之前）取", capture in 0 until async)
        val types = body.indexOf("val types = hostImageMimeTypes")
        assertTrue("宿主声明同样在点图时取", types in 0 until async)

        val commitAt = body.indexOf("GalleryInsert.commit(this, file, mime)")
        val checkBeforeCommit = body.lastIndexOf("galleryFieldChanged(fieldKey)", commitAt)
        assertTrue("commitContent 前要比对输入框", checkBeforeCommit in async until commitAt)
        val dropped = body.substring(checkBeforeCommit, commitAt)
        assertTrue("换框要删掉从未交出去的暂存件", "file.delete()" in dropped)
        assertTrue("换框要提示", "toast(TEXT_GALLERY_FIELD_CHANGED)" in dropped)

        // 「宿主收不了图」那条回退：原先在后台线程直接进兜底，兜底取到的已是解密后的框
        val incapable = TestSources.blockAfter(body, "if (!capable)")
        val check = incapable.indexOf("galleryFieldChanged(fieldKey)")
        val fallback = incapable.indexOf("fallbackToClipboard(item, bytes)")
        assertTrue("回退前要回主线程", "ui.post" in incapable)
        assertTrue("回退前要先比对输入框", check in 0 until fallback)

        assertTrue(
            "比对走 GalleryInsert.sameField 口径",
            Regex("""galleryFieldChanged\(origin: String\?\): Boolean =\s*!GalleryInsert\.sameField\(origin, GalleryInsert\.galleryFieldKeyOf\(currentInputEditorInfo\)\)""")
                .containsMatchIn(ime),
        )
    }
}
