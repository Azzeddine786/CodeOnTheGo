package dev.warsha.engine

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Cooperative cancellation shared by builds, network calls and agents. */
class CancelToken {
	private val flag = AtomicBoolean(false)
	private val listeners = CopyOnWriteArrayList<() -> Unit>()
	val isCancelled: Boolean get() = flag.get()

	fun cancel() {
		if (flag.compareAndSet(false, true)) listeners.forEach { runCatching { it() } }
	}

	fun check() { if (isCancelled) throw CancelledException() }

	/** Runs [block] with [onCancel] armed, so a blocking call can be interrupted from another thread. */
	fun <T> whileArmed(onCancel: () -> Unit, block: () -> T): T {
		listeners.add(onCancel)
		try {
			if (isCancelled) onCancel()
			return block()
		} finally {
			listeners.remove(onCancel)
		}
	}
}

class CancelledException : RuntimeException("Cancelled")

fun ByteArray.toHex(separator: String = ""): String = joinToString(separator) { "%02X".format(it) }

fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex().lowercase()
fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))

/** Write to a sibling temp file, fsync, then rename, so a crash never leaves a half-written file. */
fun File.writeAtomically(bytes: ByteArray) {
	val dir = absoluteFile.parentFile
	if (dir != null && !dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot create $dir")
	val tmp = File.createTempFile(".warsha", ".tmp", dir)
	try {
		FileOutputStream(tmp).use { it.write(bytes); it.flush(); it.fd.sync() }
		if (exists() && canExecute()) tmp.setExecutable(true)
		if (!tmp.renameTo(this)) throw IOException("Cannot replace $this")
	} finally {
		tmp.delete()
	}
}

fun File.writeAtomically(text: String) = writeAtomically(text.toByteArray(Charsets.UTF_8))
