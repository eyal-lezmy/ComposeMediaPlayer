package io.github.kdroidfilter.composemediaplayer.vlc

import com.sun.jna.Library
import com.sun.jna.Native
import io.github.kdroidfilter.composemediaplayer.util.buildLocalLogger
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.io.File
import java.net.JarURLConnection
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal val vlcLogger = buildLocalLogger("VlcNativeInit")

/**
 * Loads the libVLC natives **bundled with the application** — never a user-installed VLC.
 *
 * The vendored libs (`resources/vlc/<platform>/`) reference `@rpath/libvlccore.dylib` but carry no
 * baked `LC_RPATH`, and the host process is `java` (no rpath either), so `@rpath` can't resolve on its
 * own. Fix: extract the libs + plugins to a cache dir, `System.load` **libvlccore first** by absolute
 * path — dyld then registers it under its install name `@rpath/libvlccore.dylib`, which satisfies both
 * libvlc and every plugin — load libvlc by absolute path, and point `VLC_PLUGIN_PATH` at the
 * plugins so libvlccore finds them without a system VLC.
 *
 * **Changing the bundled libVLC version is not a drop-in.** Desktop subtitles reach the picture
 * through a libVLC 3 behaviour that libVLC 4 removed, and the loss is silent — the player still
 * reports the subtitle track as selected. Read
 * `docs/tasks/pending/153-libvlc-4-migration.md` before bumping, and run
 * `:mediaplayer:jvmTest --tests "*VmemSubtitleProbeTest*"` after: it decides on a frame.
 */
object VlcNativeInit {

    private interface LibC : Library {
        fun setenv(name: String, value: String, overwrite: Int): Int
    }

    @Volatile
    private var factory: VlcFactory? = null

    /**
     * Receives libVLC's own log messages as `(level, module, message)` — set it **before** the first
     * playback, since it decides how the shared factory is created.
     *
     * libVLC is the only component that knows why a stream stopped: the player API reports a frozen
     * picture and a silent state, while the log says `http: connection failed` or
     * `vout: picture is too late` in as many words. Nothing here reads it; the host application
     * decides what to do with the lines.
     */
    @Volatile
    var nativeLogListener: ((String, String, String) -> Unit)? = null

    /**
     * libVLC args: skip the on-disk plugins cache (we scan VLC_PLUGIN_PATH directly), no title OSD.
     *
     * Verbosity is decided by [nativeLogListener]: `--quiet` sets libVLC's verbosity to -1, which
     * drops messages *before* they reach any log callback, so a listener has to be paired with
     * `--verbose`. Without one, stay quiet — the messages would only go to stderr.
     *
     * `--verbose=1` (errors and warnings), not `2`: the verbosity argument is libVLC's *only*
     * filter, so debug level would push thousands of messages a minute through a JNA callback while
     * video is decoding — perturbing the frame timing that a stall investigation is measuring. The
     * failures worth catching announce themselves at those two levels (`connection failed`,
     * `picture is too late`).
     */
    private val factoryArgs: Array<String>
        get() = listOfNotNull(
            if (nativeLogListener != null) "--verbose=1" else "--quiet",
            "--no-plugins-cache",
            "--no-video-title-show",
            httpProxy()?.let { "--http-proxy=$it" },
        ).toTypedArray()

    /**
     * Opt-in diagnostic proxy (e.g. `tools/http_probe_proxy.py`), read from `OKAMP_VLC_HTTP_PROXY`.
     *
     * An **instance** argument, not a per-media `:http-proxy=` option: passed per media it was
     * accepted without complaint and then ignored — the proxy saw no connection at all while
     * playback ran normally (measured 2026-08-16). Off unless the environment asks for it, so
     * nothing ships behind a proxy by accident.
     */
    private fun httpProxy(): String? = System.getenv("OKAMP_VLC_HTTP_PROXY")?.takeIf { it.isNotBlank() }

    /** Shared factory, initialised once. Throws with an actionable message if natives are missing. */
    fun factory(): VlcFactory =
        factory ?: synchronized(this) {
            factory ?: createFactory().also { factory = it }
        }

    private fun createFactory(): VlcFactory {
        val dir = extractNatives()
        val libDir = File(dir, "lib")

        // 1. Preload libvlccore by absolute path so every @rpath/libvlccore.dylib reference resolves.
        System.load(File(libDir, "libvlccore.dylib").absolutePath)

        // 2. Point libvlccore at the bundled plugins (no system VLC, no cache scan of system paths).
        val pluginsDir = File(dir, "plugins").absolutePath
        try {
            Native.load("c", LibC::class.java).setenv("VLC_PLUGIN_PATH", pluginsDir, 1)
        } catch (e: Throwable) {
            vlcLogger.e { "setenv(VLC_PLUGIN_PATH) failed: ${e.message}" }
        }

        vlcLogger.d { "libVLC natives ready at $dir" }
        val api = Native.load(
            File(libDir, "libvlc.dylib").absolutePath, LibVlc::class.java,
            mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"),
        )
        return VlcFactory(api, factoryArgs, nativeLogListener)
    }

    /** Extract the vendored libs + plugins for this platform to a stable cache dir (idempotent). */
    internal fun extractNatives(
        cache: File = File(System.getProperty("java.io.tmpdir"), "composemediaplayer-vlc/${currentPlatformDir()}"),
    ): File {
        val platform = currentPlatformDir()
        val base = "/vlc/$platform"
        val libDir = File(cache, "lib").apply { mkdirs() }
        val pluginsDir = File(cache, "plugins").apply { mkdirs() }

        copyResource("$base/lib/libvlccore.dylib", File(libDir, "libvlccore.dylib"))
        copyResource("$base/lib/libvlc.dylib", File(libDir, "libvlc.dylib"))

        // plugins.index lists every plugin filename shipped for this platform.
        val index = readResourceLines("$base/plugins.index")
        if (index.isEmpty()) error("VLC plugins.index missing/empty for $platform — natives not bundled")
        for (name in index) {
            copyResource("$base/plugins/$name", File(pluginsDir, name))
        }
        prunePlugins(pluginsDir, index.toSet())
        return cache
    }

    /**
     * Deletes anything in the cache the current bundle no longer ships. libVLC loads every file it
     * finds under `VLC_PLUGIN_PATH`, not the ones [readResourceLines] named, so a plugin dropped
     * from the bundle keeps being loaded on every machine that once extracted it — which would
     * quietly undo a plugin trim (a licence decision, not a size one) on exactly the developer
     * machines that have run the library longest.
     */
    private fun prunePlugins(pluginsDir: File, keep: Set<String>) {
        pluginsDir.listFiles().orEmpty()
            .filter { it.name !in keep }
            .forEach {
                vlcLogger.d { "removing stale bundled plugin ${it.name}" }
                it.delete()
            }
    }

    /**
     * Whether libVLC is bundled for the OS/arch this JVM runs on — only macOS arm64 today. Cheap: it
     * reads two system properties and loads nothing, so a caller can pick another backend (or tell
     * the user) before [factory] would throw.
     */
    val isBundledForThisPlatform: Boolean
        get() {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            val arch = System.getProperty("os.arch").orEmpty().lowercase()
            return os.contains("mac") && (arch == "aarch64" || arch == "arm64")
        }

    private fun currentPlatformDir(): String {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        return when {
            isBundledForThisPlatform -> "darwin-aarch64"
            os.contains("mac") -> throw UnsupportedOperationException(
                "Bundled libVLC not shipped for macOS $arch yet (only arm64 is bundled)."
            )
            else -> throw UnsupportedOperationException(
                "Bundled libVLC not shipped for $os/$arch yet."
            )
        }
    }

    /**
     * Extracts [resource] to [target], reusing what is already there **only when it is the size the
     * bundle ships**.
     *
     * "The file exists and isn't empty" is not enough: a copy cut short (the process killed
     * mid-extraction) and a leftover from an older bundle both pass that test and then stay forever,
     * because the cache dir is stable across versions. libVLC reports such a file as nothing at all
     * — a truncated `libts_plugin.dylib` becomes `no demux modules matched`, i.e. every MPEG-TS
     * stream failing with "VLC is unable to open the MRL", with the plugin named only in a
     * `-vv` warning nobody sees.
     *
     * The copy itself goes through a temp file and an atomic rename, so a kill mid-write leaves the
     * previous file (or nothing) rather than a new truncated one.
     */
    private fun copyResource(resource: String, target: File) {
        val expected = resourceSize(resource)
        val cached = target.length()
        if (target.isFile && (if (expected >= 0) cached == expected else cached > 0)) return
        if (target.isFile) {
            vlcLogger.d { "re-extracting ${target.name}: $cached bytes on disk, $expected expected" }
        }
        val stream = VlcNativeInit::class.java.getResourceAsStream(resource)
            ?: error("Bundled VLC resource missing: $resource")
        val partial = File(target.parentFile, "${target.name}.partial")
        stream.use { input -> partial.outputStream().use { input.copyTo(it) } }
        partial.setExecutable(true)
        Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /** Size [resource] occupies in the bundle, or `-1` when the packaging doesn't declare one. */
    private fun resourceSize(resource: String): Long {
        val url = VlcNativeInit::class.java.getResource(resource) ?: return -1L
        return runCatching {
            when (val connection = url.openConnection()) {
                is JarURLConnection -> connection.jarEntry.size
                else -> connection.contentLengthLong
            }
        }.getOrDefault(-1L)
    }

    private fun readResourceLines(resource: String): List<String> =
        VlcNativeInit::class.java.getResourceAsStream(resource)?.use { s ->
            s.bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() }
        } ?: emptyList()
}

/** One shared instance for app playback. Probes own their separate instances. */
class VlcFactory internal constructor(
    internal val api: LibVlc,
    args: Array<String>,
    listener: ((String, String, String) -> Unit)? = null,
    debug: Boolean = false,
) {
    private interface Printf : Library {
        fun vsnprintf(buffer: ByteArray, capacity: Long, format: Pointer, args: Pointer?): Int
    }

    internal val instance = checkNotNull(api.libvlc_new(args.size, args)) { api.libvlc_errmsg() ?: "libvlc_new failed" }

    // JNA holds callbacks weakly. Losing this reference while VLC was logging once crashed
    // vlc_vaLog about 20 seconds into playback. Keep it through log_unset and release.
    private val log = listener?.let { receive ->
        val libc = Native.load("c", Printf::class.java)
        LibVlc.Log { _, level, ctx, format, args ->
            if (debug || level >= 3) callback(Unit) {
                val module = PointerByReference()
                // The context and va_list expire on return. Only this context accessor is
                // valid here. Never call back into the player or retain a native argument.
                api.libvlc_log_get_context(ctx, module, null, null)
                val bytes = ByteArray(4096)
                if (libc.vsnprintf(bytes, bytes.size.toLong(), format, args) >= 0) {
                    val name = when (level) { 0 -> "DEBUG"; 2 -> "NOTICE"; 3 -> "WARNING"; else -> "ERROR" }
                    receive(name, module.value?.getString(0, "UTF-8") ?: "?", Native.toString(bytes, "UTF-8").trim())
                }
            }
        }.also { api.libvlc_log_set(instance, it, null) }
    }

    @JvmName("release")
    internal fun release() {
        if (log != null) api.libvlc_log_unset(instance)
        api.libvlc_release(instance)
    }
}
