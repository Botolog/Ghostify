package xyz.botolog.ghostify.python

import android.content.Context
import java.io.File
import timber.log.Timber

/**
 * Locates the bundled QuickJS runtime used by yt-dlp to solve YouTube's
 * JavaScript (n/sig) challenges, and makes it exec()-able by Python.
 *
 * Packaging:
 * - `src/main/jniLibs/<abi>/libqjsbin.so` is the patched QuickJS-ng `qjs`
 *   executable. It must be named `lib*.so` or the package manager will not
 *   extract it; its ELF RUNPATH is `$ORIGIN`, so it finds the sibling
 *   `libqjs.so`.
 * - `src/main/jniLibs/<abi>/libqjs.so` is QuickJS-ng's shared library.
 * - `useLegacyPackaging = true` extracts `lib/<abi>/` to
 *   `applicationInfo.nativeLibraryDir`, the only location from which an app
 *   may `exec()` on Android 10+ (see [FfmpegLocator]).
 *
 * The absolute path is handed to `ghostify_dl.configure_js_runtime(...)` at
 * boot; yt-dlp then receives `js_runtimes = {"quickjs": {"path": ...}}`.
 */
internal object JsRuntimeLocator {

    private const val BUNDLED_EXECUTABLE = "libqjsbin.so"
    private const val BUNDLED_LIBRARY = "libqjs.so"

    @Volatile
    private var cached: File? = null

    /**
     * Returns the bundled QuickJS executable, made executable if needed.
     *
     * @param context the application context for accessing the native library directory.
     * @return the executable [File] in the APK's native library directory.
     * @throws IllegalArgumentException if the bundled runtime is missing.
     */
    fun ensureExecutable(context: Context): File {
        Timber.i("JsRuntimeLocator.ensureExecutable: START")
        cached?.let {
            Timber.i("JsRuntimeLocator.ensureExecutable: returning cached ${it.path}")
            return it
        }
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val bundled = File(nativeDir, BUNDLED_EXECUTABLE)
        val library = File(nativeDir, BUNDLED_LIBRARY)
        require(bundled.isFile && library.isFile) {
            "Bundled QuickJS runtime missing at ${bundled.path}; expected " +
                "src/main/jniLibs/<abi>/$BUNDLED_EXECUTABLE and $BUNDLED_LIBRARY"
        }
        if (!bundled.canExecute()) {
            bundled.setExecutable(true, false)
        }
        cached = bundled
        Timber.i("JsRuntimeLocator.ensureExecutable: returning ${bundled.path}")
        return bundled
    }

    /** Absolute path to the executable (set by [ensureExecutable]); null before boot. */
    val executablePath: String?
        get() = cached?.absolutePath
}