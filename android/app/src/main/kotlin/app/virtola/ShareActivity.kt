package app.virtola

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import org.json.JSONArray
import java.io.File

/**
 * Target of Android's share menu: saves the shared files (or text) in a
 * machine's download folder. Asks which machine when there are several.
 */
class ShareActivity : Activity() {
    private data class Target(val id: String, val name: String, val running: Boolean)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return // copying continues in the old thread
        val targets = machines()
        when {
            targets.isEmpty() -> {
                Toast.makeText(this, "Set up a container machine first, or start one with an encrypted home folder.", Toast.LENGTH_LONG).show()
                finish()
            }
            targets.size == 1 -> save(targets[0])
            else -> AlertDialog.Builder(this)
                .setTitle("Save to which machine?")
                .setItems(targets.map { if (it.running) "${it.name} (running)" else it.name }.toTypedArray()) { _, i ->
                    save(targets[i])
                }
                .setOnCancelListener { finish() }
                .show()
        }
    }

    /** Set-up container machines, running ones first. */
    private fun machines(): List<Target> {
        val installer = Virtola.installer(this)
        val runner = Virtola.runner(this)
        val json = runCatching { JSONArray(File(filesDir, "machines.json").readText()) }
            .getOrNull() ?: return emptyList()
        return (0 until json.length()).map { json.getJSONObject(it) }
            .filter { it.optString("backend") == "container" }
            .map { Target(it.getString("id"), it.optString("name", "Machine"), runner.isRunning(it.getString("id"))) }
            .filter { runCatching { installer.isInstalled(it.id) }.getOrDefault(false) }
            // An encrypted home exists only while the machine runs.
            .filter { it.running || !HomeVault.isSealed(File(filesDir, "machines/${it.id}")) }
            .sortedByDescending { it.running }
    }

    private fun save(target: Target) {
        val uris = sharedUris()
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        if (uris.isEmpty() && text.isNullOrEmpty()) return finish()
        val dir = FileTransfer.downloadDir(Virtola.runtime(this).rootfsDir(target.id))
        Toast.makeText(this, "Copying to ${target.name}…", Toast.LENGTH_SHORT).show()
        Thread {
            val names = if (uris.isNotEmpty()) {
                FileTransfer.receive(this, uris, dir)
            } else {
                listOfNotNull(runCatching { FileTransfer.receiveText(text!!, dir) }.getOrNull())
            }
            val folder = "~/${dir.name}"
            val message = when {
                names.isEmpty() -> "Could not save to ${target.name}."
                names.size == 1 -> "Saved ${names[0]} to $folder on ${target.name}."
                else -> "Saved ${names.size} files to $folder on ${target.name}."
            }
            runOnUiThread {
                Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
                finish()
            }
        }.apply { name = "share-receive" }.start()
    }

    @Suppress("DEPRECATION")
    private fun sharedUris(): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM))
        Intent.ACTION_SEND_MULTIPLE ->
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
        else -> emptyList()
    }
}
