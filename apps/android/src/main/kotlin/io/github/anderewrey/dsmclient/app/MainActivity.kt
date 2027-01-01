// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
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

/**
 * Three screens: Home (login and preparation), Explore (what the NAS holds and what the players get), Settings. To check and to
 * choose, never to listen: the players do that, through [NasDocuments].
 */
class MainActivity : Activity() {
    private val scope = MainScope()
    private var job: Job? = null
    private var loggedIn = false

    /** Logged in before, but the NAS does not answer: what is on the phone is shown. */
    private var away = false

    /** The list of the songs is on the phone. */
    private var listed = false

    private val status by lazy { findViewById<TextView>(R.id.status) }
    private val form by lazy { findViewById<View>(R.id.form) }
    private val nas by lazy { findViewById<EditText>(R.id.nas) }
    private val account by lazy { findViewById<EditText>(R.id.account) }
    private val password by lazy { findViewById<EditText>(R.id.password) }
    private val otp by lazy { findViewById<EditText>(R.id.otp) }
    private val action by lazy { findViewById<Button>(R.id.action) }
    private val retry by lazy { findViewById<Button>(R.id.retry) }
    private val doubt by lazy { findViewById<View>(R.id.doubt) }
    private val doubtText by lazy { findViewById<TextView>(R.id.doubt_text) }
    private val sync by lazy { findViewById<View>(R.id.sync) }
    private val syncStatus by lazy { findViewById<TextView>(R.id.sync_status) }
    private val syncBattery by lazy { findViewById<Button>(R.id.sync_battery) }
    private val cacheSpace by lazy { findViewById<TextView>(R.id.cache_space) }
    private val cacheClear by lazy { findViewById<Button>(R.id.cache_clear) }
    private val syncAction by lazy { findViewById<Button>(R.id.sync_action) }
    private val syncLimit by lazy { findViewById<Button>(R.id.sync_limit) }
    private val syncPercent by lazy { findViewById<TextView>(R.id.sync_percent) }
    private val syncBar by lazy { findViewById<ProgressBar>(R.id.sync_bar) }
    private val logout by lazy { findViewById<View>(R.id.log_out) }
    private val explore by lazy { findViewById<ViewGroup>(R.id.explore) }
    private val screens by lazy { listOf(findViewById(R.id.home), explore, findViewById<View>(R.id.settings)) }
    private val tabs by lazy { listOf<Button>(findViewById(R.id.tab_home), findViewById(R.id.tab_explore), findViewById(R.id.tab_settings)) }
    private var tab = HOME
    private var watch: Job? = null
    private var state: NasLibrary.State? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(applicationContext)
        setContentView(R.layout.main)
        val login = Login(this)
        AppLog.hide(login.nas)
        nas.setText(login.nas)
        account.setText(login.account)
        action.setOnClickListener { if (job != null) job?.cancel() else login() }
        logout.setOnClickListener { logout() }
        tabs.forEachIndexed { index, button -> button.setOnClickListener { choose(index) } }
        retry.setOnClickListener { resume() }
        findViewById<View>(R.id.debug).setOnClickListener { startActivity(Intent(this, DebugActivity::class.java)) }
        findViewById<View>(R.id.doubt_accept).setOnClickListener {
            scope.launch {
                withContext(Dispatchers.Default) { NasLibrary.accept(this@MainActivity) }
                showSync()
            }
        }
        syncAction.setOnClickListener { prepare() }
        syncLimit.setOnClickListener { chooseLimit() }
        findViewById<TextView>(R.id.about).text =
            getString(R.string.unofficial, getString(R.string.app_name), packageManager.getPackageInfo(packageName, 0).versionName)
        cacheClear.setOnClickListener { clearCache() }
        syncBattery.setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
        findViewById<Button>(R.id.unread).setOnClickListener { chooseUnread() }
        showUnread()
        findViewById<CheckBox>(R.id.sync_wifi).apply {
            isChecked = NasLibrary.Sync(context).wifiOnly
            setOnCheckedChangeListener { _, on -> wifiOnly(on) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        }
        choose(savedInstanceState?.getInt("tab") ?: HOME)
        if (login.nas.isEmpty()) show(getString(R.string.logged_out)) else resume()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", tab)
    }

    override fun onStart() {
        super.onStart()
        if (away) resume()
        watch = scope.launch {
            while (true) {
                showLogin()
                showSync()
                if (tab == EXPLORE) (explore.getChildAt(0) as? ExploreView)?.tick()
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

    @Deprecated("Android 12 and older")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() = back()

    private fun back() {
        if (tab == EXPLORE && (explore.getChildAt(0) as? ExploreView)?.back() == true) return
        if (tab != HOME) choose(HOME) else finish()
    }

    private fun choose(index: Int) {
        tab = index
        screens.forEachIndexed { at, view -> view.visibility = if (at == index) View.VISIBLE else View.GONE }
        tabs.forEachIndexed { at, button ->
            button.isSelected = at == index
            button.setTypeface(null, if (at == index) Typeface.BOLD else Typeface.NORMAL)
            button.alpha = if (at == index) 1f else 0.7f
        }
        if (index == EXPLORE) showExplore()
    }

    private fun showExplore() {
        val usable = loggedIn || listed
        if (usable && explore.getChildAt(0) is ExploreView) return
        explore.removeAllViews()
        if (usable) explore.addView(ExploreView(this, scope, ::chooseLimit)) else layoutInflater.inflate(R.layout.explore_logged_out, explore)
    }

    /** Takes up the remembered login. A client already in use by a player is kept. */
    private fun resume() = start("resume") {
        listed = withContext(Dispatchers.Default) { NasLibrary.catalog(this@MainActivity) != null }
        if (tab == EXPLORE) showExplore()
        try {
            shared(SharedNas.open(this))
        } catch (e: java.io.IOException) {
            away = false
            loggedIn = false
            show(getString(if (listed) R.string.login_again else R.string.logged_out))
        } catch (e: DsmException) {
            away = listed && !SharedNas.isRefusal(e)
            loggedIn = away
            throw e
        }
    }

    /** What was learned of the login while the screen was there. */
    private fun showLogin() {
        if (job != null || !loggedIn) return
        val refusal = SharedNas.refusal
        if (refusal != null) {
            away = false
            loggedIn = false
            listed = NasLibrary.catalog(this) != null
            show(explain(refusal))
        } else if (away && SharedNas.connected) resume()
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
        // Without the NAS too: the password must leave the phone.
        val dsm = SharedNas.client ?: SharedNas.connect(this, Login(this).nas)
        dsm.logout()
        SharedNas.forget(dsm)
        ShareService.stop(this)
        NasLibrary.Sync(this).on = false
        NasLibrary.forget(this)
        loggedIn = false
        away = false
        listed = false
        choose(HOME)
        explore.removeAllViews()
        show(getString(R.string.logged_out))
    }

    private fun shared(dsm: DsmClient) {
        loggedIn = true
        away = false
        AppLog.add("connected by ${dsm.route()}")
        // Now that a screen is shown: Android refuses it later.
        ShareService.start(this)
        NasLibrary.refresh(this)
        if (NasLibrary.Sync(this).on) scope.launch(Dispatchers.Default) { SyncJob.start(this@MainActivity, shown = true) }
        PreloadJob.start(this)
        show(getString(R.string.shared, Login(this).nas, getString(R.string.app_name)))
        if (tab == EXPLORE) showExplore()
    }

    private suspend fun showSync() {
        sync.visibility = if (loggedIn) View.VISIBLE else View.GONE
        syncLimit.text = getString(R.string.sync_limit, NasLibrary.Sync(this).limitGb)
        if (!loggedIn) {
            doubt.visibility = View.GONE
            return
        }
        val now = withContext(Dispatchers.Default) { NasLibrary.state(this@MainActivity) }
        state = now
        val few = NasLibrary.doubtful(this)
        doubt.visibility = if (few != null) View.VISIBLE else View.GONE
        if (few != null) doubtText.text = getString(R.string.doubt, few, now.songs)
        showCache()
        if (syncPercent.text.toString() != now.title) syncPercent.text = now.title
        syncBar.progress = now.percent
        syncBar.isIndeterminate = !now.known
        syncBar.visibility = if (!now.known || now.running || now.prepared > 0) View.VISIBLE else View.GONE
        if (syncStatus.text.toString() != now.text) syncStatus.text = now.text
        syncAction.setText(if (going(now)) R.string.sync_stop else R.string.sync_start)
        syncAction.isEnabled = now.songs > 0
        // With everything there, new songs follow by themselves.
        syncAction.visibility = if (now.known && now.prepared == now.songs && !now.running) View.GONE else View.VISIBLE
        syncBattery.visibility = if (NasLibrary.Sync(this).on && now.left > 0 && Power.restricted(this)) View.VISIBLE else View.GONE
    }

    /** Running, or to go on by itself. */
    private fun going(now: NasLibrary.State) = now.running ||
        NasLibrary.Sync(this).on && now.left > 0 && NasLibrary.lastEnd.let { it == null || it == ScanSync.End.FAILED }

    private fun prepare() {
        val now = state ?: return
        val choice = NasLibrary.Sync(this)
        if (going(now)) {
            choice.on = false
            SyncJob.cancel(this)
        } else {
            NasLibrary.store(this)?.restore()
            choice.on = true
            SyncJob.start(this, shown = true)
        }
        scope.launch { showSync() }
    }

    /** A download under way keeps the network it was started for: started again. */
    private fun wifiOnly(on: Boolean) {
        val choice = NasLibrary.Sync(this)
        choice.wifiOnly = on
        if (!loggedIn) return
        PreloadJob.restart(this)
        if (!choice.on) return
        SyncJob.cancel(this)
        scope.launch {
            while (NasLibrary.sync != null) delay(100)
            if (choice.on) SyncJob.start(this@MainActivity, shown = true)
        }
    }

    private fun showCache() {
        cacheSpace.text = getString(R.string.cache_space, English.size(this, state?.used ?: 0))
        cacheClear.isEnabled = (state?.used ?: 0) > 0
    }

    /** A smaller choice applies at once. */
    private fun tidy() = scope.launch {
        withContext(Dispatchers.Default) { NasLibrary.tidy(this@MainActivity) }
        showSync()
    }

    private fun clearCache() {
        AlertDialog.Builder(this)
            .setTitle(R.string.cache_clear)
            .setMessage(R.string.cache_clear_help)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.cache_clear) { _, _ ->
                // Otherwise it would come back at once.
                NasLibrary.Sync(this).on = false
                SyncJob.cancel(this)
                PreloadJob.cancel(this)
                scope.launch {
                    while (NasLibrary.sync != null || PreloadJob.running != null) delay(100)
                    withContext(Dispatchers.Default) { NasLibrary.cache(this@MainActivity)?.clear() }
                    SharedNas.blocks.clear()
                    AppLog.add("cache: cleared")
                    showSync()
                }
            }
            .show()
    }

    private fun showUnread() {
        findViewById<Button>(R.id.unread).text =
            getString(R.string.unread, getString(NasLibrary.Sync(this).unread.label))
    }

    /** Read again at each failure: applies at once. */
    private fun chooseUnread() {
        val choice = NasLibrary.Sync(this)
        AlertDialog.Builder(this)
            .setTitle(R.string.unread_title)
            .setSingleChoiceItems(NasLibrary.Unread.entries.map { getString(it.label) }.toTypedArray(), choice.unread.ordinal) { dialog, which ->
                choice.unread = NasLibrary.Unread.entries[which]
                AppLog.add("settings: for a song that cannot be read, ${choice.unread}")
                dialog.dismiss()
                showUnread()
            }
            .show()
    }

    private fun chooseLimit() {
        val choice = NasLibrary.Sync(this)
        // The choice of an older version may not be in the list.
        val limits = (NasLibrary.limits + choice.limitGb).distinct().sorted()
        AlertDialog.Builder(this)
            .setTitle(R.string.sync_limit_title)
            .setSingleChoiceItems(limits.map { getString(R.string.sync_gb, it) }.toTypedArray(), limits.indexOf(choice.limitGb)) { dialog, which ->
                choice.limitGb = limits[which]
                dialog.dismiss()
                tidy()
            }
            .show()
    }

    private fun start(name: String, work: suspend () -> Unit) {
        if (job != null) return
        job = scope.launch {
            show(getString(R.string.connecting))
            var failed: String? = null
            var canRetry = name == "resume"
            try {
                work()
            } catch (e: CancellationException) {
                failed = getString(if (loggedIn) R.string.away else R.string.logged_out)
            } catch (e: Exception) {
                AppLog.add("$name: ${e::class.simpleName} ${(e as? DsmException)?.message.orEmpty()}")
                failed = explain(e) + if (away) "\n\n" + getString(R.string.away) else ""
                if (e is DsmException && SharedNas.isRefusal(e)) canRetry = false // It takes what is asked above.
            }
            job = null
            show(failed ?: status.text, canRetry = failed != null && canRetry)
        }
        // The button is "Cancel" from now on.
        show(status.text)
    }

    private fun show(message: CharSequence, canRetry: Boolean = false) {
        status.text = message
        val busy = job != null
        if (!loggedIn) sync.visibility = View.GONE
        form.visibility = if (loggedIn) View.GONE else View.VISIBLE
        for (field in listOf(nas, account, password, otp)) field.isEnabled = !busy
        action.visibility = if (loggedIn && !busy) View.GONE else View.VISIBLE
        action.setText(if (busy) R.string.cancel else R.string.log_in)
        logout.visibility = if (loggedIn && !busy) View.VISIBLE else View.GONE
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
            is DsmException.LoginRequired -> getString(if (listed) R.string.login_again else R.string.logged_out)
            is DsmException.PermissionDenied -> getString(R.string.error_permission)
            is DsmException.ApiNotFound -> getString(R.string.error_no_audio_station)
            else -> getString(R.string.error_other, e::class.simpleName)
        }
    }

    private companion object {
        const val HOME = 0
        const val EXPLORE = 1
    }
}
