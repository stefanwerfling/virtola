package app.virtola

import android.os.Build
import android.system.Os
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted home folders: /home and /root of a machine are kept encrypted in
 * machines/<id>/vault while it is stopped, and are plain files only while it
 * runs (then protected by Android's own storage encryption alone).
 *
 * Android gives apps no way to mount an encrypted filesystem, so files are
 * encrypted one by one when the machine stops ("sealing") and decrypted when
 * it starts ("unsealing"). Files left untouched since unsealing (same inode
 * and change time, which programs cannot set back, unlike the modification
 * time) keep their encrypted copy, so sealing after a session only encrypts
 * what changed.
 *
 * Unsealing writes only into real folders below /home and /root, never
 * through a symbolic link: the index (or a crafted archive's vault) could
 * otherwise send writes outside the machine, into the app's own files.
 *
 * Keys:
 *  - Files and the index (paths, modes, times, links) are encrypted with
 *    AES-256-GCM, in chunks, with a session key made for each sealing.
 *  - Session keys are encrypted with the vault's RSA public key, so sealing
 *    needs no unlocking, also after a crash when the app was killed.
 *  - The RSA private key is stored twice: encrypted with a key derived from
 *    the user's password (PBKDF2), and with a key in the Android Keystore
 *    that can only be used shortly after the user unlocked with fingerprint,
 *    face or the phone's screen lock. Fingerprints or a screen lock change
 *    can make the Keystore copy unusable; the password always works.
 *
 * What it protects: confidentiality. Without the password (or the unlocked
 * phone) nobody reads the home folders, also from an exported file. It does
 * not prove where a vault came from: anyone with the public key in
 * vault.json can write a valid index, and that is on purpose (sealing works
 * without unlocking, also after a crash). A signed index would not help:
 * whoever can change an exported file can change its root filesystem, which
 * is neither encrypted nor checked, and so whatever the machine does with
 * its home once unlocked; a file made from scratch brings its own keys
 * anyway. Proving an export unchanged would take a signature over the whole
 * file. What the index can never do is make unsealing write outside /home
 * and /root (see above).
 *
 * States (vault/state): sealed (vault holds the files, no plain files),
 * unsealing (vault holds them, plain files incomplete), open (plain files
 * hold them). After a crash, [recover] brings every vault back to sealed
 * without losing data.
 */
object HomeVault {
    private const val TAG = "VirtolaVault"

    /** Folders of the root filesystem that are encrypted. */
    val PROTECTED = listOf("home", "root")

    private const val CHUNK = 256 * 1024
    private const val TAG_BITS = 128
    private const val PBKDF2_ITERATIONS = 600_000
    /** How long after unlocking the Keystore key can be used. */
    const val DEVICE_AUTH_SECONDS = 30
    private const val STREAM_MAGIC = 0x56545631 // "VTV1"
    private const val INDEX_MAGIC = 0x56544931 // "VTI1"

    private const val SEALED = "sealed"
    private const val UNSEALING = "unsealing"
    private const val OPEN = "open"

    /** Why a vault could not be unlocked; [code] goes to Flutter. */
    class VaultException(val code: String, message: String) : Exception(message)

    private class Entry(
        val path: String,
        val kind: Char, // f file, d directory, l symbolic link
        val mode: Int,
        val mtime: Long, // ms
        val size: Long,
        val blob: String?,
        val session: Int,
        val target: String?,
    )

    /** Identifies a file's content as written by unsealing: inode and change time (ns). */
    private data class Stamp(val inode: Long, val ctime: Long)

    /** What an unsealed vault needs to seal again without re-encrypting all. */
    private class Unlocked(
        val keys: Map<Int, SecretKey>,
        val entries: Map<String, Entry>,
        val session: Int,
        /** Files as unsealing wrote them; only these may keep their encrypted copy. */
        val stamps: Map<String, Stamp>,
    )

    private val unlocked = ConcurrentHashMap<String, Unlocked>()
    private val locks = ConcurrentHashMap<String, Any>()
    private val random = SecureRandom()

    private fun lockOf(id: String) = locks.getOrPut(id) { Any() }
    private fun vaultDir(machineDir: File) = File(machineDir, "vault")
    private fun metaFile(machineDir: File) = File(vaultDir(machineDir), "vault.json")
    private fun stateFile(machineDir: File) = File(vaultDir(machineDir), "state")
    private fun indexFile(machineDir: File) = File(vaultDir(machineDir), "index")
    private fun blobDir(machineDir: File) = File(vaultDir(machineDir), "blobs")
    private fun alias(id: String) = "virtola-vault-$id"

    fun exists(machineDir: File) = metaFile(machineDir).exists()

    /** Whether the home folder is encrypted right now (machine stopped). */
    fun isSealed(machineDir: File) = exists(machineDir) && state(machineDir) == SEALED

    /** Whether the fingerprint / screen lock copy of the key is there. */
    fun hasDeviceKey(machineDir: File) =
        runCatching { JSONObject(metaFile(machineDir).readText()).has("device") }.getOrDefault(false)

    private fun state(machineDir: File) = runCatching { stateFile(machineDir).readText().trim() }.getOrDefault(SEALED)

    private fun setState(machineDir: File, state: String) {
        val tmp = File(vaultDir(machineDir), "state.tmp")
        FileOutputStream(tmp).use { it.write(state.toByteArray()); it.fd.sync() }
        check(tmp.renameTo(stateFile(machineDir))) { "Cannot save the vault state" }
    }

    // --- Setting up and removing ---------------------------------------------

    /**
     * Encrypts the home folder of a stopped machine with [password]. With
     * [deviceAuth] (the user unlocked just now), fingerprint and screen lock
     * can unlock it too.
     */
    fun create(id: String, machineDir: File, rootfs: File, password: String, deviceAuth: Boolean) =
        synchronized(lockOf(id)) {
            require(password.isNotEmpty()) { "A password is needed." }
            check(!exists(machineDir)) { "The home folder is encrypted already." }
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(3072, random) }.generateKeyPair()
            val meta = JSONObject()
                .put("version", 1)
                .put("publicKey", b64(pair.public.encoded))
                .put("password", wrapWithPassword(pair.private.encoded, password))
            if (deviceAuth) {
                runCatching { wrapWithDevice(id, pair.private.encoded) }
                    .onSuccess { meta.put("device", it) }
                    .onFailure { Log.w(TAG, "No fingerprint / screen lock unlocking for $id", it) }
            }
            vaultDir(machineDir).mkdirs()
            blobDir(machineDir).mkdirs()
            setState(machineDir, OPEN)
            writeAtomically(metaFile(machineDir), meta.toString().toByteArray())
            // The (not running) machine's plain files are its current state.
            sealLocked(id, machineDir, rootfs)
        }

    /** Decrypts the home folder for good and removes the vault. */
    fun remove(id: String, machineDir: File, rootfs: File, key: PrivateKey) = synchronized(lockOf(id)) {
        if (!exists(machineDir)) return@synchronized
        if (state(machineDir) != OPEN) unsealLocked(id, machineDir, rootfs, key)
        unlocked.remove(id)
        MachineInstaller.deleteTree(vaultDir(machineDir).toPath())
        deleteDeviceKey(id)
    }

    /**
     * Sets a new password; with [deviceAuth] (the user unlocked just now),
     * fingerprint and screen lock unlocking is made anew too.
     */
    fun changePassword(id: String, machineDir: File, key: PrivateKey, password: String, deviceAuth: Boolean) =
        synchronized(lockOf(id)) {
            require(password.isNotEmpty()) { "A password is needed." }
            val meta = JSONObject(metaFile(machineDir).readText())
            meta.put("password", wrapWithPassword(key.encoded, password))
            if (deviceAuth) {
                runCatching { wrapWithDevice(id, key.encoded) }
                    .onSuccess { meta.put("device", it) }
                    .onFailure {
                        // The old Keystore key is gone already.
                        meta.remove("device")
                        Log.w(TAG, "No fingerprint / screen lock unlocking for $id", it)
                    }
            }
            writeAtomically(metaFile(machineDir), meta.toString().toByteArray())
        }

    /** Drops the fingerprint / screen lock copy of the key (it cannot be used here). */
    fun forgetDeviceKey(machineDir: File) {
        val meta = JSONObject(metaFile(machineDir).readText())
        if (meta.remove("device") != null) writeAtomically(metaFile(machineDir), meta.toString().toByteArray())
    }

    /** Forgets the Keystore key of a deleted machine. */
    fun deleteDeviceKey(id: String) {
        runCatching { keyStore().deleteEntry(alias(id)) }
    }

    // --- Unlocking -------------------------------------------------------------

    /** The vault's private key, from [password] or, if null, the Keystore. */
    fun privateKey(id: String, machineDir: File, password: String?): PrivateKey {
        val meta = JSONObject(metaFile(machineDir).readText())
        val encoded = if (password != null) {
            try {
                unwrapWithPassword(meta.getJSONObject("password"), password)
            } catch (e: AEADBadTagException) {
                throw VaultException("WRONG_PASSWORD", "Wrong password.")
            }
        } else {
            val device = meta.optJSONObject("device")
                ?: throw VaultException("DEVICE_KEY_INVALID", "Unlock with the password.")
            try {
                unwrapWithDevice(id, device)
            } catch (e: UserNotAuthenticatedException) {
                throw VaultException("NEED_AUTH", "Unlock first.")
            } catch (e: KeyPermanentlyInvalidatedException) {
                throw VaultException("DEVICE_KEY_INVALID", "The screen lock changed; unlock with the password.")
            } catch (e: java.security.GeneralSecurityException) {
                Log.w(TAG, "Keystore unlocking failed for $id", e)
                throw VaultException("DEVICE_KEY_INVALID", "Unlock with the password.")
            }
        }
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(encoded))
    }

    // --- Sealing and unsealing -------------------------------------------------

    /** Decrypts the home folder before the machine starts. */
    fun unseal(id: String, machineDir: File, rootfs: File, key: PrivateKey) = synchronized(lockOf(id)) {
        unsealLocked(id, machineDir, rootfs, key)
    }

    /** Encrypts the home folder after the machine stopped. */
    fun seal(id: String, machineDir: File, rootfs: File) = synchronized(lockOf(id)) {
        if (exists(machineDir) && state(machineDir) == OPEN) sealLocked(id, machineDir, rootfs)
    }

    /**
     * Brings vaults of machines that are not running back to sealed after
     * the app was killed: plain files of an unfinished unsealing are dropped,
     * those of a machine that was running are encrypted again.
     */
    fun recover(id: String, machineDir: File, rootfs: File) = synchronized(lockOf(id)) {
        if (!exists(machineDir)) return@synchronized
        when (state(machineDir)) {
            UNSEALING -> {
                wipePlain(rootfs)
                setState(machineDir, SEALED)
            }
            OPEN -> sealLocked(id, machineDir, rootfs)
            SEALED -> wipePlain(rootfs) // leftovers of an interrupted wipe
        }
    }

    private fun unsealLocked(id: String, machineDir: File, rootfs: File, key: PrivateKey) {
        when (state(machineDir)) {
            OPEN -> return
            UNSEALING, SEALED -> {}
        }
        val (keys, session, entries) = readIndex(machineDir, key)
        wipePlain(rootfs)
        setState(machineDir, UNSEALING)
        val started = System.nanoTime()
        val dirs = ArrayList<Entry>()
        val stamps = HashMap<String, Stamp>()
        try {
            for (e in entries) {
                val target = realFolder(rootfs, e.path.substringBeforeLast('/')).resolve(e.path.substringAfterLast('/'))
                when (e.kind) {
                    'd' -> {
                        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(target)
                        dirs += e
                    }
                    'l' -> Files.createSymbolicLink(target, Paths.get(e.target!!))
                    'f' -> {
                        val sessionKey = keys[e.session] ?: throw IOException("Missing key for ${e.path}")
                        File(blobDir(machineDir), e.blob!!).inputStream().buffered().use { input ->
                            // A new file only: never one already there, nor through a link.
                            Files.newOutputStream(
                                target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS,
                            ).use { decryptStream(sessionKey, input, it) }
                        }
                        setMode(target, e.mode)
                        Files.setLastModifiedTime(target, FileTime.fromMillis(e.mtime))
                        stamps[e.path] = stamp(target)
                    }
                    else -> throw IOException("Unknown entry ${e.kind} for ${e.path}")
                }
            }
            // Directories last, deepest first: a read-only one would block its files.
            for (e in dirs.asReversed()) {
                val p = File(rootfs, e.path).toPath()
                setMode(p, e.mode)
                runCatching { Files.setLastModifiedTime(p, FileTime.fromMillis(e.mtime)) }
            }
        } catch (t: Throwable) {
            // The vault still holds everything: drop the partial plain files.
            runCatching { wipePlain(rootfs); setState(machineDir, SEALED) }
                .onFailure { Log.e(TAG, "Cannot drop the partial home of $id", it) }
            throw t
        }
        setState(machineDir, OPEN)
        unlocked[id] = Unlocked(keys, entries.associateBy { it.path }, session, stamps)
        Log.i(TAG, "Unsealed $id: ${entries.size} entries in ${(System.nanoTime() - started) / 1_000_000} ms")
    }

    private fun sealLocked(id: String, machineDir: File, rootfs: File) {
        val started = System.nanoTime()
        val publicKey = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(unb64(JSONObject(metaFile(machineDir).readText()).getString("publicKey"))))
        // Without the keys of the last unsealing (app restarted), all is
        // encrypted anew with a fresh session.
        val previous = unlocked.remove(id)
        val session = (previous?.session ?: 0) + 1
        val sessionKey = newAesKey()
        val keys = HashMap(previous?.keys.orEmpty()).apply { put(session, sessionKey) }
        val old = previous?.entries.orEmpty()
        val blobs = blobDir(machineDir).apply { mkdirs() }
        val entries = ArrayList<Entry>()
        var encrypted = 0

        for (top in PROTECTED) {
            val root = File(rootfs, top).toPath()
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) continue
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir != root) entries += Entry(rel(rootfs, dir), 'd', mode(dir), attrs.lastModifiedTime().toMillis(), 0, null, 0, null)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val path = rel(rootfs, file)
                    when {
                        attrs.isSymbolicLink ->
                            entries += Entry(path, 'l', 0, 0, 0, null, 0, Files.readSymbolicLink(file).toString())
                        attrs.isRegularFile -> {
                            val mtime = attrs.lastModifiedTime().toMillis()
                            val size = attrs.size()
                            val before = old[path]
                            // Size and modification time alone could be kept by a
                            // program that changed the file; the change time cannot.
                            val reuse = before != null && before.kind == 'f' && before.size == size &&
                                before.mtime == mtime && previous?.stamps?.get(path) == stamp(file) &&
                                File(blobs, before.blob!!).exists()
                            entries += if (reuse) {
                                Entry(path, 'f', mode(file), mtime, size, before!!.blob, before.session, null)
                            } else {
                                val blob = newBlobName()
                                val out = File(blobs, blob)
                                Files.newInputStream(file).buffered().use { input ->
                                    FileOutputStream(out).use { encryptStream(sessionKey, input, it); it.fd.sync() }
                                }
                                encrypted++
                                Entry(path, 'f', mode(file), mtime, size, blob, session, null)
                            }
                        }
                        // Sockets, pipes and device nodes do not outlive the machine.
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = throw exc
            })
        }

        val usedSessions = entries.filter { it.kind == 'f' }.map { it.session }.toSet() + session
        writeIndex(machineDir, publicKey, session, keys.filterKeys { it in usedSessions }, entries)
        setState(machineDir, SEALED)
        // Only now, with the new index saved, are old copies and plain files dropped.
        val used = entries.mapNotNull { it.blob }.toSet()
        blobs.listFiles().orEmpty().filter { it.name !in used }.forEach { it.delete() }
        wipePlain(rootfs)
        Log.i(TAG, "Sealed $id: ${entries.size} entries, $encrypted encrypted, in ${(System.nanoTime() - started) / 1_000_000} ms")
    }

    /**
     * Empties /home and /root, keeping the folders themselves. One the guest
     * replaced with a link is removed as a link (and made a folder again),
     * never followed: that would empty the folder it points to.
     */
    private fun wipePlain(rootfs: File) {
        for (top in PROTECTED) {
            val dir = realFolder(rootfs, top)
            dir.toFile().listFiles().orEmpty().forEach { MachineInstaller.deleteTree(it.toPath()) }
        }
    }

    /**
     * The folder [path] (relative, '/'-separated) in [rootfs], made where
     * missing. Every step must be a real folder; a link or a file among them
     * is an error, except a top folder (/home, /root) that is no folder: the
     * guest may replace it, so it is removed and made a folder again.
     */
    internal fun realFolder(rootfs: File, path: String): Path {
        var p = rootfs.toPath()
        for ((i, name) in path.split('/').withIndex()) {
            require(name.isNotEmpty() && name != "." && name != "..") { "Bad path $path" }
            p = p.resolve(name)
            if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) continue
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                if (i > 0) throw IOException("Not a folder: ${rootfs.toPath().relativize(p)}")
                Files.delete(p) // deletes a link itself, not what it points to
            }
            Files.createDirectory(p)
        }
        return p
    }

    private fun stamp(p: Path): Stamp {
        val st = Os.lstat(p.toString())
        val ctime = if (Build.VERSION.SDK_INT >= 27) st.st_ctim.tv_sec * 1_000_000_000L + st.st_ctim.tv_nsec
        else st.st_ctime * 1_000_000_000L
        return Stamp(st.st_ino, ctime)
    }

    // --- Index ---------------------------------------------------------------

    private fun writeIndex(machineDir: File, publicKey: PublicKey, session: Int, keys: Map<Int, SecretKey>, entries: List<Entry>) {
        val indexKey = newAesKey()
        val json = JSONObject()
            .put("session", session)
            .put("keys", JSONObject().apply { keys.forEach { (n, k) -> put(n.toString(), b64(k.encoded)) } })
            .put("entries", JSONArray().apply {
                for (e in entries) put(
                    JSONObject().put("p", e.path).put("k", e.kind.toString()).apply {
                        if (e.kind != 'l') put("m", e.mode).put("t", e.mtime)
                        if (e.kind == 'f') put("s", e.size).put("b", e.blob).put("n", e.session)
                        if (e.kind == 'l') put("l", e.target)
                    },
                )
            })
        val wrapped = rsa(Cipher.ENCRYPT_MODE, publicKey).doFinal(indexKey.encoded)
        val bytes = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).apply {
                writeInt(INDEX_MAGIC)
                writeInt(wrapped.size)
                write(wrapped)
                flush()
            }
            encryptStream(indexKey, ByteArrayInputStream(json.toString().toByteArray()), out)
        }.toByteArray()
        writeAtomically(indexFile(machineDir), bytes)
    }

    private fun readIndex(machineDir: File, key: PrivateKey): Triple<Map<Int, SecretKey>, Int, List<Entry>> {
        val input = DataInputStream(indexFile(machineDir).inputStream().buffered())
        val json = input.use {
            if (it.readInt() != INDEX_MAGIC) throw IOException("Not a vault index")
            val wrapped = ByteArray(it.readInt().also { n -> if (n !in 1..4096) throw IOException("Bad index") })
            it.readFully(wrapped)
            val indexKey = SecretKeySpec(rsa(Cipher.DECRYPT_MODE, key).doFinal(wrapped), "AES")
            val out = ByteArrayOutputStream()
            decryptStream(indexKey, it, out)
            JSONObject(out.toString("UTF-8"))
        }
        val keys = json.getJSONObject("keys").let { k ->
            k.keys().asSequence().associate { it.toInt() to (SecretKeySpec(unb64(k.getString(it)), "AES") as SecretKey) }
        }
        val list = json.getJSONArray("entries")
        val entries = (0 until list.length()).map { i ->
            val o = list.getJSONObject(i)
            val path = o.getString("p")
            // Never write outside /home and /root, whatever the index says.
            require(
                PROTECTED.any { path.startsWith("$it/") } &&
                    path.split('/').all { it.isNotEmpty() && it != "." && it != ".." },
            ) { "Bad path $path" }
            // Blobs are named by newBlobName; anything else could name a file
            // outside the vault (a crafted archive brings its own index).
            val blob = o.optString("b")
            require(blob.isEmpty() || BLOB_NAME.matches(blob)) { "Bad blob $blob" }
            Entry(
                path, o.getString("k")[0], o.optInt("m", 0x1ed), o.optLong("t"), o.optLong("s"),
                o.optString("b").takeIf { it.isNotEmpty() }, o.optInt("n"), o.optString("l").takeIf { it.isNotEmpty() },
            )
        }
        return Triple(keys, json.getInt("session"), entries)
    }

    // --- Chunked AES-GCM stream ------------------------------------------------
    // Header: magic, 8-byte random nonce prefix. Each chunk of up to CHUNK
    // bytes is sealed with nonce = prefix || chunk number, and the last one is
    // marked in its associated data, so reordering or cutting off is detected.

    private fun encryptStream(key: SecretKey, input: InputStream, output: OutputStream) {
        val prefix = ByteArray(8).also(random::nextBytes)
        DataOutputStream(output).apply { writeInt(STREAM_MAGIC); write(prefix); flush() }
        var current = readChunk(input)
        var index = 0
        while (true) {
            val next = if (current.size == CHUNK) readChunk(input) else ByteArray(0)
            val last = next.isEmpty()
            output.write(gcm(Cipher.ENCRYPT_MODE, key, prefix, index, last).doFinal(current))
            if (last) break
            current = next
            index++
        }
        output.flush()
    }

    private fun decryptStream(key: SecretKey, input: InputStream, output: OutputStream) {
        val head = DataInputStream(input)
        if (head.readInt() != STREAM_MAGIC) throw IOException("Not an encrypted file")
        val prefix = ByteArray(8).also { head.readFully(it) }
        val sealedSize = CHUNK + TAG_BITS / 8
        var current = readChunk(input, sealedSize)
        var index = 0
        while (true) {
            val next = if (current.size == sealedSize) readChunk(input, sealedSize) else ByteArray(0)
            val last = next.isEmpty()
            output.write(gcm(Cipher.DECRYPT_MODE, key, prefix, index, last).doFinal(current))
            if (last) break
            current = next
            index++
        }
    }

    private fun readChunk(input: InputStream, size: Int = CHUNK): ByteArray {
        val buf = ByteArray(size)
        var n = 0
        while (n < size) {
            val r = input.read(buf, n, size - n)
            if (r < 0) break
            n += r
        }
        return if (n == size) buf else buf.copyOf(n)
    }

    private fun gcm(mode: Int, key: SecretKey, prefix: ByteArray, index: Int, last: Boolean): Cipher {
        val nonce = ByteBuffer.allocate(12).put(prefix).putInt(index).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(byteArrayOf(if (last) 1 else 0))
        }
    }

    // --- Key wrapping --------------------------------------------------------

    private fun wrapWithPassword(secret: ByteArray, password: String): JSONObject {
        val salt = ByteArray(16).also(random::nextBytes)
        val kek = passwordKey(password, salt, PBKDF2_ITERATIONS)
        val iv = ByteArray(12).also(random::nextBytes)
        val ct = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, kek, GCMParameterSpec(TAG_BITS, iv)) }
            .doFinal(secret)
        return JSONObject().put("kdf", "PBKDF2WithHmacSHA256").put("iterations", PBKDF2_ITERATIONS)
            .put("salt", b64(salt)).put("iv", b64(iv)).put("data", b64(ct))
    }

    private fun unwrapWithPassword(o: JSONObject, password: String): ByteArray {
        val kek = passwordKey(password, unb64(o.getString("salt")), o.getInt("iterations"))
        return Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(TAG_BITS, unb64(o.getString("iv")))) }
            .doFinal(unb64(o.getString("data")))
    }

    private fun passwordKey(password: String, salt: ByteArray, iterations: Int): SecretKey {
        val started = System.nanoTime()
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password.toCharArray(), salt, iterations, 256)).encoded
        Log.i(TAG, "Password key derived in ${(System.nanoTime() - started) / 1_000_000} ms")
        return SecretKeySpec(bytes, "AES")
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun wrapWithDevice(id: String, secret: ByteArray): JSONObject {
        deleteDeviceKey(id)
        val spec = KeyGenParameterSpec.Builder(alias(id), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setUserAuthenticationParameters(
                        DEVICE_AUTH_SECONDS,
                        KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
                    )
                } else {
                    @Suppress("DEPRECATION")
                    setUserAuthenticationValidityDurationSeconds(DEVICE_AUTH_SECONDS)
                }
            }
            .build()
        val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }.generateKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        return JSONObject().put("iv", b64(cipher.iv)).put("data", b64(cipher.doFinal(secret)))
    }

    private fun unwrapWithDevice(id: String, o: JSONObject): ByteArray {
        val key = keyStore().getKey(alias(id), null) as? SecretKey
            ?: throw KeyPermanentlyInvalidatedException()
        return Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, unb64(o.getString("iv")))) }
            .doFinal(unb64(o.getString("data")))
    }

    private fun rsa(mode: Int, key: java.security.Key) = Cipher.getInstance("RSA/ECB/OAEPPadding").apply {
        init(mode, key, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
    }

    // --- Helpers -------------------------------------------------------------

    private fun newAesKey(): SecretKey = SecretKeySpec(ByteArray(32).also(random::nextBytes), "AES")

    private val BLOB_NAME = Regex("[0-9a-f]{32}")

    private fun newBlobName() = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    private fun rel(rootfs: File, p: Path) = rootfs.toPath().relativize(p).toString()

    private val PERMS = listOf(
        PosixFilePermission.OTHERS_EXECUTE, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_READ,
        PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_READ,
        PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_READ,
    )

    private fun mode(p: Path): Int {
        val set = Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS)
        return PERMS.withIndex().sumOf { (bit, perm) -> if (perm in set) 1 shl bit else 0 }
    }

    private fun setMode(p: Path, mode: Int) {
        runCatching {
            Files.setPosixFilePermissions(p, PERMS.withIndex().filter { (bit, _) -> mode and (1 shl bit) != 0 }.map { it.value }.toSet())
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
        check(tmp.renameTo(target)) { "Cannot save ${target.name}" }
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)
}
