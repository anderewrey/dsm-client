// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.DsmException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The only screen: log in, see that the NAS is shared, log out. The players do the rest through [NasDocuments]. */
class MainActivity : Activity() {
    private val scope = MainScope()
    private var job: Job? = null
    private var loggedIn = false

    private val status by lazy { findViewById<TextView>(R.id.status) }
    private val form by lazy { findViewById<View>(R.id.form) }
    private val nas by lazy { findViewById<EditText>(R.id.nas) }
    private val account by lazy { findViewById<EditText>(R.id.account) }
    private val password by lazy { findViewById<EditText>(R.id.password) }
    private val otp by lazy { findViewById<EditText>(R.id.otp) }
    private val action by lazy { findViewById<Button>(R.id.action) }
    private val retry by lazy { findViewById<Button>(R.id.retry) }
    private val sync by lazy { findViewById<View>(R.id.sync) }
    private val syncStatus by lazy { findViewById<TextView>(R.id.sync_status) }
    private val syncAction by lazy { findViewById<Button>(R.id.sync_action) }
    private val syncLimit by lazy { findViewById<Button>(R.id.sync_limit) }
    private var watch: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(applicationContext)
        setContentView(R.layout.main)
        val login = Login(this)
        AppLog.hide(login.nas)
        nas.setText(login.nas)
        account.setText(login.account)
        action.setOnClickListener {
            when {
                job != null -> job?.cancel()
                loggedIn -> logout()
                else -> login()
            }
        }
        retry.setOnClickListener { resume() }
        findViewById<View>(R.id.log).setOnClickListener { startActivity(Intent(this, LogActivity::class.java)) }
        syncAction.setOnClickListener { prepare() }
        syncLimit.setOnClickListener { chooseLimit() }
        if (login.nas.isEmpty()) show(getString(R.string.logged_out)) else resume()
    }

    override fun onStart() {
        super.onStart()
        watch = scope.launch {
            while (true) {
                showSync()
                delay(1000)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        watch?.cancel()
    }

    override fun onDestroy() {
        super.onDestroy()
        // The client stays: a player may be reading from the NAS.
        scope.cancel()
    }

    /** Takes up the remembered login. A client already in use by a player is kept. */
    private fun resume() = start("resume") {
        try {
            shared(SharedNas.open(this))
        } catch (e: java.io.IOException) {
            show(getString(R.string.logged_out))
        }
    }

    private fun login() {
        val typed = nas.text.toString().trim()
        val name = account.text.toString().trim()
        val secret = password.text.toString()
        val code = otp.text.toString().trim().ifEmpty { null }
        if (typed.isEmpty() || name.isEmpty() || secret.isEmpty()) return
        start("login") {
            val dsm = SharedNas.connect(this, typed)
            try {
                dsm.login(name, secret, "${getString(R.string.app_name)} ${Build.MODEL}", code, true)
            } catch (e: Exception) {
                SharedNas.forget(dsm)
                throw e
            }
            // Another account may see other songs.
            if (Login(this).run { nas != typed || account != name }) NasLibrary.forget(this)
            Login(this).keep(typed, name)
            password.text.clear()
            otp.text.clear()
            otp.visibility = View.GONE
            shared(dsm)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
    }

    private fun logout() = start("logout") {
        SharedNas.client?.let { dsm ->
            dsm.logout()
            SharedNas.forget(dsm)
        }
        ShareService.stop(this)
        NasLibrary.Sync(this).on = false
        NasLibrary.forget(this)
        loggedIn = false
        show(getString(R.string.logged_out))
    }

    private fun shared(dsm: DsmClient) {
        loggedIn = true
        AppLog.add("connected by ${dsm.route()}")
        // Now that a screen is shown: Android refuses it later.
        ShareService.start(this)
        NasLibrary.refresh(this)
        if (NasLibrary.Sync(this).on) scope.launch(Dispatchers.Default) { SyncJob.start(this@MainActivity, shown = true) }
        show(getString(R.string.shared, Login(this).nas, getString(R.string.app_name)))
    }

    private suspend fun showSync() {
        sync.visibility = if (loggedIn) View.VISIBLE else View.GONE
        if (!loggedIn) return
        val state = withContext(Dispatchers.Default) { NasLibrary.state(this@MainActivity) }
        if (syncStatus.text.toString() != state.text) syncStatus.text = state.text
        val on = NasLibrary.Sync(this).on && state.left > 0 && NasLibrary.lastEnd.let { it == null || it == ScanSync.End.FAILED }
        syncAction.setText(if (state.running || on) R.string.sync_stop else if (state.left == 0) R.string.sync_again else R.string.sync_start)
        syncAction.isEnabled = NasLibrary.catalog(this) != null
        syncLimit.text = getString(R.string.sync_limit, NasLibrary.Sync(this).limitGb)
    }

    private fun prepare() {
        val choice = NasLibrary.Sync(this)
        when (syncAction.text) {
            getString(R.string.sync_stop) -> {
                choice.on = false
                SyncJob.cancel(this)
            }
            else -> {
                if (syncAction.text == getString(R.string.sync_again)) NasLibrary.store(this)?.forgetScans()
                choice.on = true
                SyncJob.start(this, shown = true)
            }
        }
        scope.launch { showSync() }
    }

    private fun chooseLimit() {
        val choice = NasLibrary.Sync(this)
        AlertDialog.Builder(this)
            .setTitle(R.string.sync_limit_title)
            .setSingleChoiceItems(NasLibrary.limits.map { getString(R.string.sync_gb, it) }.toTypedArray(), NasLibrary.limits.indexOf(choice.limitGb)) { dialog, which ->
                choice.limitGb = NasLibrary.limits[which]
                dialog.dismiss()
                scope.launch { showSync() }
            }
            .show()
    }

    private fun start(name: String, work: suspend () -> Unit) {
        if (job != null) return
        job = scope.launch {
            show(getString(R.string.connecting))
            var failed: String? = null
            try {
                work()
            } catch (e: CancellationException) {
                failed = getString(R.string.logged_out)
            } catch (e: Exception) {
                AppLog.add("$name: ${e::class.simpleName} ${(e as? DsmException)?.message.orEmpty()}")
                failed = explain(e)
            }
            job = null
            show(failed ?: status.text, canRetry = failed != null && name == "resume")
        }
        // The button is "Cancel" from now on.
        show(status.text)
    }

    private fun show(message: CharSequence, canRetry: Boolean = false) {
        status.text = message
        val busy = job != null
        form.visibility = if (loggedIn) View.GONE else View.VISIBLE
        for (field in listOf(nas, account, password, otp)) field.isEnabled = !busy
        action.setText(if (busy) R.string.cancel else if (loggedIn) R.string.log_out else R.string.log_in)
        retry.visibility = if (canRetry) View.VISIBLE else View.GONE
    }

    private fun explain(e: Exception): String {
        if (e is DsmException.OtpRequired || e is DsmException.OtpRejected) {
            otp.visibility = View.VISIBLE
            otp.text.clear()
            otp.requestFocus()
        }
        return when (e) {
            is DsmException.InvalidUrl -> getString(R.string.error_nas)
            is DsmException.UnknownQuickConnectId -> getString(R.string.error_id)
            is DsmException.Network -> getString(R.string.error_network)
            is DsmException.InvalidCredentials -> getString(R.string.error_credentials)
            is DsmException.OtpRequired -> getString(R.string.error_otp)
            is DsmException.OtpRejected -> getString(R.string.error_otp_rejected)
            is DsmException.LoginRequired -> getString(R.string.logged_out)
            is DsmException.PermissionDenied -> getString(R.string.error_permission)
            is DsmException.ApiNotFound -> getString(R.string.error_no_audio_station)
            else -> getString(R.string.error_other, e::class.simpleName)
        }
    }
}
