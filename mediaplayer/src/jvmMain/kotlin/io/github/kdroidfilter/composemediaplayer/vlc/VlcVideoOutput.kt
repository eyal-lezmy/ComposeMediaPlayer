package io.github.kdroidfilter.composemediaplayer.vlc

import com.sun.jna.Native
import com.sun.jna.Pointer
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.IRect
import org.jetbrains.skia.ImageInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * libvlc_video_format_cb gives each format its own opaque token. Old and new video outputs can
 * overlap during a resolution change. Only cleanup retires a pool, and never close() its bitmaps:
 * a Compose image / recorded layer may still reference them (SkImages::RasterFromBitmap), and a
 * closed one is a null pointer under that draw. See [Pool.retire] for what is freed instead.
 */
internal class VlcVideoOutput(
    private val format: VlcSurfaceFormat,
    private val margin: Int = if (format == VlcSurfaceFormat.Planar) 2 else 0,
    private val dimensions: (Int, Int) -> Unit = { _, _ -> },
    private val displayFrame: (Frame) -> Unit,
) {
    private val ids = AtomicLong()
    private val pools = ConcurrentHashMap<Long, Pool>()

    // libVLC opens, feeds and closes a video output on one thread of its own, so `setup` is that
    // thread's first callback and `cleanup` its last. A refused setup gets no cleanup.
    private val setup = LibVlc.Setup { opaque, chroma, width, height, pitches, lines ->
        callback(0) {
            val w = width.getInt(0)
            val h = height.getInt(0)
            val planar = format == VlcSurfaceFormat.Planar
            // The extra two pixels move subtitle blending past hardware conversion (ADR 0041).
            // Chroma samples cover 2x2 luma blocks. Keep layout based on the unpadded dimensions.
            fun size(n: Int) = if (planar) (n + margin + 1) and -2 else n + margin
            val pool = Pool(size(w), size(h), planar)
            val picture = pool.frames.first()
            chroma.write(0, (if (planar) "I420" else "RV32").toByteArray(), 0, 4)
            width.setInt(0, picture.width)
            height.setInt(0, picture.height)
            picture.planes.forEachIndexed { index, plane ->
                pitches.setInt(index * 4L, plane.bitmap.rowBytes)
                lines.setInt(index * 4L, plane.lines)
            }
            dimensions(w, h)
            val id = ids.incrementAndGet()
            pools[id] = pool
            opaque.setPointer(0, Pointer.createConstant(id))
            pool.frames.size
        }.also { if (it == 0) detachOnReturn() }
    }.attached()

    private val cleanup = LibVlc.Cleanup { opaque ->
        callback(Unit) { pools.remove(Pointer.nativeValue(opaque))?.retire() }
        detachOnReturn()
    }.attached()

    private val lock = LibVlc.Lock { opaque, planes ->
        callback(null) {
            val frame = pools.getValue(Pointer.nativeValue(opaque)).writable()
            frame.planes.forEachIndexed { index, plane ->
                planes.setPointer(index.toLong() * Native.POINTER_SIZE, plane.address)
            }
            frame.token
        }
    }.attached()

    private val display = LibVlc.Display { opaque, picture ->
        callback(Unit) {
            val pool = pools.getValue(Pointer.nativeValue(opaque))
            val frame = pool.frames[Pointer.nativeValue(picture).toInt() - 1]
            frame.planes.forEach { it.bitmap.notifyPixelsChanged() }
            displayFrame(frame)
        }
    }.attached()

    fun install(api: LibVlc, player: Pointer) {
        api.libvlc_video_set_callbacks(player, lock, null, display, null)
        api.libvlc_video_set_format_callbacks(player, setup, cleanup)
    }

    class Pool(width: Int, height: Int, planar: Boolean) {
        val frames = Array(3) { Frame(this, it, width, height, planar) }
        private var published: Frame? = null
        private var pending: Frame? = null
        private var next = 0

        // vmem writes one picture at a time. Never reuse the published picture or the one
        // waiting for Main. If Main falls behind, replace the pending frame instead of queuing
        // mutable bitmaps for future draws.
        @Synchronized fun writable(): Frame {
            while (true) {
                val frame = frames[next]
                next = (next + 1) % frames.size
                if (frame !== published && frame !== pending) return frame
            }
        }

        @Synchronized fun offer(frame: Frame): Boolean {
            val schedule = pending == null
            pending = frame
            return schedule
        }

        /**
         * libVLC is done writing. Gives back the pixels nobody can draw any more now rather than at
         * the next garbage collection: they are native memory, so the heap never fills up and never
         * asks for one, and a few channel changes used to leave hundreds of megabytes behind.
         *
         * The picture on screen, and the one about to replace it, keep theirs until the collector
         * finds them unreachable. Publishing and drawing both happen on Main and a draw reads the
         * current picture (see [VlcVideoPlayerSurface]), so no other one can be in use.
         */
        @Synchronized fun retire() {
            for (frame in frames) if (frame !== published && frame !== pending) {
                frame.planes.forEach { it.bitmap.reset() }
            }
        }

        @Synchronized fun publish(): Frame = checkNotNull(pending).also {
            published = it
            pending = null
        }
    }

    class Frame(val pool: Pool, index: Int, val width: Int, val height: Int, planar: Boolean) {
        val token: Pointer = Pointer.createConstant(index + 1L)
        val planes = if (planar) arrayOf(
            Plane(width, height, 1), Plane(width / 2, height / 2, 1), Plane(width / 2, height / 2, 1),
        ) else arrayOf(Plane(width, height, 4))
    }

    class Plane(width: Int, height: Int, bytes: Int) {
        val lines = (height + 31) and -32
        val bitmap = Bitmap()
        val address: Pointer

        init {
            // The lock ABI requires 32-byte alignment. Skia does not promise that alignment,
            // so take a shared subset at the next boundary, retaining a padded pitch and tail.
            val type = if (bytes == 1) ColorType.GRAY_8 else ColorType.BGRA_8888
            val stride = (width * bytes + 63) and -32
            Bitmap().use { storage ->
                check(storage.allocPixels(ImageInfo(stride / bytes, lines + 1, type, ColorAlphaType.OPAQUE)))
                val base = checkNotNull(storage.peekPixels()).use { it.addr }
                val offset = ((-base and 31L) / bytes).toInt()
                check(storage.extractSubset(bitmap, IRect.makeXYWH(offset, 0, width, height)))
                val addr = checkNotNull(bitmap.peekPixels()).use { it.addr }
                check(addr != 0L && addr % 32L == 0L)
                address = Pointer(addr)
            }
        }
    }
}
