package com.jinn.inputmethod

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream

/**
 * 剪贴板图片的编解码：缩略图生成与采样解码。
 *
 * 只在采集（生成缩略图）与渲染（网格解码）两处使用，全部是纯函数式工具：
 * 输入字节、输出字节/位图，不持有状态、不碰文件与数据库 —— 采样决策可直接 JVM 单测。
 *
 * 内存口径：解码一律先 `inJustDecodeBounds` 读尺寸、再按目标长边取 `inSampleSize`（2 的幂），
 * 采集侧再退回 [Bitmap.Config.RGB_565]（缩略图不需要 alpha，内存减半）。
 * 单张上限可配（默认 20MB、最高 50MB）的原图在这条链路上的峰值 = 原字节 + 采样位图
 * （512 档 ≈ 0.5MB），与 `GalleryInsert` 的选图链路同量级。
 */
internal object ClipboardImageCodec {

    /** 缩略图长边（像素）：覆盖历史页最细档（8 列 @3x ≈ 405px）与面板网格，512 留余量 */
    const val THUMB_LONG_EDGE = 512

    /** 缩略图 JPEG 质量（有损但只用于网格展示；原图另行加密保存，粘贴走原字节） */
    const val THUMB_QUALITY = 80

    /** 目标长边对应的 2 的幂采样率（纯函数）：保证解码结果 ≥ 目标，且不超过目标的 2 倍 */
    fun sampleSizeFor(srcW: Int, srcH: Int, targetLongEdge: Int): Int {
        if (srcW <= 0 || srcH <= 0 || targetLongEdge <= 0) return 1
        var sample = 1
        var longEdge = maxOf(srcW, srcH)
        while (longEdge / 2 >= targetLongEdge) {
            longEdge /= 2
            sample *= 2
        }
        return sample
    }

    /**
     * EXIF 方向标记 → 顺时针旋转角度（0 / 90 / 180 / 270）；正常或读不出都返回 0。
     *
     * 只旋转、不做镜像（orientation 5 / 7 理论上还带水平翻转）：手机竖拍基本只产出 6 / 8，
     * 而网格缩略图里看不出镜像，为它把像素逐点翻一遍不划算。
     */
    fun rotationDegreesFor(orientation: Int): Int = when (orientation) {
        3, 4 -> 180
        5, 6 -> 90
        7, 8 -> 270
        else -> 0
    }

    /** 读 EXIF 方向标记；非 JPEG / 无标记 / 解析失败一律按「正常」处理（不抛） */
    private fun exifOrientation(bytes: ByteArray): Int = runCatching {
        android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
            .getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL,
            )
    }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)

    /**
     * 读图片尺寸（不解码像素）；读不出返回 null。
     *
     * 方向为 90 / 270 时**横竖对调**：`outWidth / outHeight` 是未旋转的原始尺寸，直接当宽高入库
     * 会让 `image_w / image_h` 与缩略图一起横躺（BUG.md L-1230）。
     */
    fun bounds(bytes: ByteArray): IntArray? {
        if (bytes.isEmpty()) return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) }
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        return if (rotationDegreesFor(exifOrientation(bytes)) % 180 == 90) {
            intArrayOf(o.outHeight, o.outWidth)
        } else {
            intArrayOf(o.outWidth, o.outHeight)
        }
    }

    /**
     * 采样专用：只读原始宽高，不做 EXIF 方向对调。
     *
     * [sampleSizeFor] 只取长边，横竖对调不影响采样；[bounds] 的方向对调是写 DB 宽高用的
     * （L-1230），两条采样路径不必为此多解析一次 EXIF。
     */
    private fun rawBounds(bytes: ByteArray): IntArray? {
        if (bytes.isEmpty()) return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) }
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        return intArrayOf(o.outWidth, o.outHeight)
    }

    /**
     * 按文件头嗅探 MIME；**认不出返回 null**（BUG.md L-1302 / L-1303，12 字节足够）。
     *
     * 认得出的格式由 [GalleryInsert.sniffImageMime] 定：JPEG / PNG / GIF / WebP / HEIF / AVIF。
     * 空字节、以及只命中兜底 `image/png` 却无完整 PNG 魔数的，都返回 null（判据见下文）。
     *
     * 与 [GalleryInsert.sniffImageMime] 的差别只有兜底这一处：那个认不出时回落 `image/png`
     * （选图入口必须给出**具体**类型，`ClipDescription` 不接受通配），而凡是「要不要收下 /
     * 按什么类型交付这份字节」的判据都不能用兜底 —— 否则任意二进制（zip / pdf）都会被当成
     * PNG 入库、导出或提交给宿主。真 PNG 与「头都不认识」由此可以区分。
     */
    fun sniffMimeOrNull(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val head = if (bytes.size <= 12) bytes else bytes.copyOf(12)
        val mime = GalleryInsert.sniffImageMime(head)
        // 兜底值是 png：只有真的带**完整 PNG 魔数**（0x89 'P' 'N' 'G'）才采信 —— 只看首字节
        // 会把「0x89 开头但不是 PNG」的文件也放行（那个返回值来自兜底，不是魔数命中）
        val isPng = head.size >= 4 &&
            (head[0].toInt() and 0xFF) == 0x89 &&
            (head[1].toInt() and 0xFF) == 0x50 &&
            (head[2].toInt() and 0xFF) == 0x4E &&
            (head[3].toInt() and 0xFF) == 0x47
        if (mime == "image/png" && !isPng) return null
        return mime
    }

    /**
     * 生成缩略图（JPEG 字节）；原图解不出像素（损坏 / 不支持的格式）返回 null ——
     * 采集侧据此仍保存原图，只是网格里显示灰块（见实施计划 §5「Keystore 失效」同款降级）。
     */
    fun thumbJpeg(bytes: ByteArray): ByteArray? = runCatching {
        val size = rawBounds(bytes) ?: return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(size[0], size[1], THUMB_LONG_EDGE)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        // 先按 EXIF 方向摆正再缩放：竖拍照片的像素本身是横的，缩略图要转过来才不横躺（BUG.md L-1230）
        val upright = rotate(decoded, rotationDegreesFor(exifOrientation(bytes)))
        val scaled = scaleToLongEdge(upright, THUMB_LONG_EDGE)
        // 缩放 / 旋转都会产出**新位图**：中间那些立刻回收 —— 采样后仍有约 1.5MB
        // （4000px 长边 sample=4 → 1000×750，RGB_565 2B/px；同一像素按渲染侧 ARGB_8888 4B/px 约 3MB），
        // 采集线程是长活池，容不得它等到下一次 GC（与「常驻进程内存纪律」同口径）
        if (upright !== decoded) decoded.recycle()
        if (scaled !== upright) upright.recycle()
        val out = ByteArrayOutputStream(64 * 1024)
        if (!scaled.compress(Bitmap.CompressFormat.JPEG, THUMB_QUALITY, out)) return null
        out.toByteArray()
    }.getOrElse {
        Diagnostics.w(TAG, "缩略图生成失败: ${it.javaClass.simpleName}")
        null
    }

    /**
     * 网格渲染解码：把（已解密的）缩略图字节按目标像素采样成位图。
     *
     * `inSampleSize` 由 [sampleSizeFor] 取 2 的幂，保证解码长边落在 `targetPx` 到 `2×targetPx` 之间。
     * 这里不设 `inPreferredConfig`，沿用系统默认 ARGB_8888（带 alpha、比采集侧的 `RGB_565` 更稳）。
     * 尺寸读不出时 [rawBounds] 返回 null，直接给 null；`BitmapFactory.decodeByteArray` 解不出
     * 像素（损坏 / 不支持的格式）也返回 null —— 交给调用方按解码失败显示灰块。
     *
     * [targetPx] 是单元格短边（像素，实测格宽与行高取小），解码结果供 `centerCrop` 缩放 —— 这里不做二次缩放，
     * 交给 ImageView 的 scaleType（与图库面板同款，省一次全尺寸位图分配）。
     */
    fun decodeForTarget(bytes: ByteArray, targetPx: Int): Bitmap? = runCatching {
        val size = rawBounds(bytes) ?: return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(size[0], size[1], targetPx.coerceAtLeast(1))
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }.getOrNull()

    /** 按顺时针角度旋转位图；0 度直接返回入参（调用方据此判断要不要回收） */
    private fun rotate(src: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return src
        return runCatching {
            Bitmap.createBitmap(
                src, 0, 0, src.width, src.height,
                android.graphics.Matrix().apply { postRotate(degrees.toFloat()) },
                true,
            )
        }.getOrDefault(src)
    }

    private fun scaleToLongEdge(src: Bitmap, target: Int): Bitmap {
        val longEdge = maxOf(src.width, src.height)
        if (longEdge <= 0 || longEdge <= target) return src
        val ratio = target.toFloat() / longEdge
        val w = (src.width * ratio).toInt().coerceAtLeast(1)
        val h = (src.height * ratio).toInt().coerceAtLeast(1)
        return runCatching { Bitmap.createScaledBitmap(src, w, h, true) }.getOrDefault(src)
    }

    private const val TAG = "ClipboardImageCodec"
}
