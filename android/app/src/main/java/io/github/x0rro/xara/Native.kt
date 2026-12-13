// From the xara project (https://github.com/NR5P/xara, android/…/Native.kt), MIT licence.
// The package and names must stay as they are: they match the JNI symbols in libxara_ffi.so.
package io.github.x0rro.xara

/** The xara modem (third_party/xara, crates/xara-ffi); it runs exactly as the `xara` command does. */
object Native {
    /** False when this build has no libxara_ffi.so (built without Rust). */
    val available: Boolean = try {
        System.loadLibrary("xara_ffi"); true
    } catch (e: UnsatisfiedLinkError) {
        false
    }

    external fun version(): String

    /** Starts xara with command-line options; returns a handle, or 0 if one is already running. */
    external fun start(args: Array<String>): Long

    /** False once the modem has stopped by itself (bad options, audio failure). */
    external fun running(handle: Long): Boolean

    /** Stops the modem, releasing PTT first, and frees the handle. Returns the exit status. */
    external fun stop(handle: Long): Int

    /** Tune carrier on/off (at most 20 s); false when not running. */
    external fun tune(on: Boolean): Boolean

    /** TX drive in dB (-30..0) while running; false when not running. */
    external fun setDrive(db: Double): Boolean

    /** The next line xara logged, or null. */
    external fun nextLog(): String?

    /** The next piece of what the modem received, as readable text, or null. */
    external fun nextReceived(): String?

    // Added by PatDroid (patches/xara/0001-listen-tap.patch):

    /** Audio tap on or off: what the modem hears, and what it sends while keyed. */
    external fun listen(on: Boolean)

    /** Fills buf with tapped audio (mono, 16-bit, 48 kHz), waiting up to waitMs; samples, or -1 when off. */
    external fun listenRead(buf: ShortArray, waitMs: Int): Int
}
