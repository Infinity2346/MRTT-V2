package com.mrtt.client

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.File
import java.io.InputStream

/** Своя картинка на фон. Хранится копия в приложении: уменьшенная и без сведений о месте и дате съёмки. */
internal object LookPicture {
    private const val MAX_SIDE = 2048
    const val MAX_BYTES = 6 * 1024 * 1024

    fun file(context: Context) = File(File(context.filesDir, "look").apply { mkdirs() }, "picture.jpg")
    private fun previous(context: Context) = File(context.filesDir, "look/previous.jpg")

    fun decode(context: Context, uri: Uri): Bitmap = decode(ImageDecoder.createSource(context.contentResolver, uri))

    /** Картинка из файла оформления друга: принимается, только если Android прочитал её как снимок. */
    fun decodeShared(input: InputStream): Bitmap {
        val bytes = input.readBytes()
        require(bytes.size in 1..MAX_BYTES) { "Картинка слишком большая" }
        return decode(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes)))
    }

    fun write(context: Context, bitmap: Bitmap) {
        val target = file(context)
        val part = File(target.path + ".part")
        // Перекодирование убирает место, дату и модель телефона.
        part.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it)) { "Не удалось сохранить картинку" } }
        check(part.renameTo(target)) { "Не удалось сохранить картинку" }
    }

    fun backup(context: Context) {
        val current = file(context)
        if (current.isFile) current.copyTo(previous(context), overwrite = true) else previous(context).delete()
    }

    fun restore(context: Context) {
        val old = previous(context)
        if (old.isFile) old.copyTo(file(context), overwrite = true)
    }

    private fun decode(source: ImageDecoder.Source): Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val side = maxOf(info.size.width, info.size.height)
        if (side > MAX_SIDE) {
            decoder.setTargetSize(
                (info.size.width.toLong() * MAX_SIDE / side).toInt().coerceAtLeast(1),
                (info.size.height.toLong() * MAX_SIDE / side).toInt().coerceAtLeast(1),
            )
        }
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.isMutableRequired = false
    }

    fun load(context: Context): Bitmap? {
        val file = file(context)
        if (!file.isFile) return null
        return runCatching { decode(ImageDecoder.createSource(file)) }.getOrNull()
    }

    /** Размытие уменьшением: работает на любом Android и не тормозит. */
    fun blur(source: Bitmap, strength: Float): Bitmap {
        if (strength <= .02f) return source
        val steps = (1 + strength.coerceAtMost(1f) * 5f).toInt()
        val sizes = ArrayList<Pair<Int, Int>>()
        var bitmap = source
        repeat(steps) {
            if (minOf(bitmap.width, bitmap.height) < 12) return@repeat
            sizes += bitmap.width to bitmap.height
            bitmap = Bitmap.createScaledBitmap(bitmap, bitmap.width / 2, bitmap.height / 2, true)
        }
        // Обратно тоже по шагам, иначе видны квадраты. До полного размера не нужно: экран растянет сам.
        for ((w, h) in sizes.asReversed()) {
            if (maxOf(w, h) > 1024) break
            bitmap = Bitmap.createScaledBitmap(bitmap, w, h, true)
        }
        return bitmap
    }
}
