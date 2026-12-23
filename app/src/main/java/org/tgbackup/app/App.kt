package org.tgbackup.app

import android.app.Application
import android.content.Intent
import android.os.Build
import io.sentry.android.core.SentryAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.tgbackup.app.tg.AuthUi
import org.tgbackup.app.data.Store
import org.tgbackup.app.engine.JobManager
import org.tgbackup.app.engine.LogBus
import org.tgbackup.app.engine.SentryOnce
import org.tgbackup.app.export.ExportManager
import org.tgbackup.app.memory.MemoryWatch
import org.tgbackup.app.service.BackupService
import org.tgbackup.app.tg.AccountClient
import org.tgbackup.app.tg.AccountManager
import java.util.Collections
import java.util.WeakHashMap
import org.tgbackup.app.update.AppUpdater

class App : Application() {

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var store: Store
        private set
    lateinit var log: LogBus
        private set
    lateinit var accounts: AccountManager
        private set
    lateinit var jobs: JobManager
        private set
    lateinit var exports: ExportManager
        private set
    lateinit var updates: AppUpdater
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        SentryAndroid.init(this) { options ->
            options.dsn = SENTRY_DSN
            options.release = "tgbackup-export@${BuildConfig.VERSION_NAME}"
            options.tracesSampleRate = 0.0
            options.isAttachThreads = true
        }
        SentryOnce.init(filesDir)
        log = LogBus(filesDir)
        store = Store(filesDir)
        accounts = AccountManager(filesDir, log) { "native ${android.os.Debug.getNativeHeapAllocatedSize() / 1048576}MB" }
        jobs = JobManager(store, accounts, log, scope) { exports }
        exports = ExportManager(filesDir, accounts, log)
        // Official releases only: checked now and once a day while the process lives.
        updates = AppUpdater(this, log, scope)
        updates.start()
        if (store.migratedFromLegacy) {
            log.info("ההגדרות יובאו מהגרסה הקודמת. יש להתחבר מחדש לכל חשבון (פעם אחת).")
        }
        accounts.startMaintenance(scope, isBusy = { jobs.accountInUse(it) })

        // Keep one TDLib client per configured account.
        scope.launch {
            store.config.map { it.accounts }.distinctUntilChanged().collect { accounts.sync(it) }
        }
        // Settings → מטמון: the limit each account may keep.
        scope.launch {
            store.config.map { it.cache.perAccountMb }.distinctUntilChanged().collect { accounts.cacheLimitMb = it }
        }
        // The source's latest id of every job ("מתוך Y" on its card), read without running it: once per client
        // instance, when it first logs in (which is also how a saved session comes back after launch, and a refreshed
        // one after its refresh). A map change (another account's refresh) does not read again for instances already
        // handled.
        val readyHandled = Collections.newSetFromMap(WeakHashMap<AccountClient, Boolean>())
        scope.launch {
            accounts.clients.collectLatest { clients ->
                coroutineScope {
                    clients.forEach { (id, client) ->
                        if (synchronized(readyHandled) { client in readyHandled }) return@forEach
                        launch {
                            client.auth.first { it is AuthUi.Ready }
                            if (!synchronized(readyHandled) { readyHandled.add(client) }) return@launch
                            // In the app scope: the next map change must not cancel it. After the account's refresh,
                            // whose gate is still open when the new instance becomes ready.
                            scope.launch {
                                accounts.awaitIdle(listOf(id))
                                store.config.value.jobs.filter { id in it.accountIds }.forEach { j ->
                                    launch { runCatching { jobs.refreshLatest(j.id) } }
                                }
                            }
                        }
                    }
                }
            }
        }
        // Memory: a reading every minute, Sentry on a step up, and why earlier runs ended (see MemoryWatch).
        val memory = MemoryWatch(this, log, jobs, accounts, filesDir)
        scope.launch(Dispatchers.IO) {
            runCatching { memory.reportPastExits() }
            memory.run()
        }
        // A foreground service holds the process alive whenever any job runs.
        scope.launch {
            jobs.anyRunning.collect { running -> if (running) startBackupService() }
        }
    }

    fun startBackupService() {
        val intent = Intent(this, BackupService::class.java)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        }.onFailure { log.warn("לא ניתן להפעיל שירות רקע: ${it.message}") }
    }

    companion object {
        // The takeout-export branch reports to its own Sentry project, apart from
        // the regular TG Backup builds.
        const val SENTRY_DSN = "https://e02d804de729ebc80b61b875138bc50e@o4510215210598400.ingest.de.sentry.io/4512308552859728"

        lateinit var instance: App
            private set
    }
}
