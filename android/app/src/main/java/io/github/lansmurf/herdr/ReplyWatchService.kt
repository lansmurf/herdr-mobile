package io.github.lansmurf.herdr

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.takeWhile

private const val WATCH = "reply-watch"
private const val REPLIES = "replies"
internal const val OPEN_TERMINAL = "open-terminal"

// All transitions run on the main thread, including the handoff at Activity.onStop.
internal object ReplyWatches {
    private var foreground = true
    private var service: Intent? = null
    private var latest: Tree? = null
    private val pending = mutableMapOf<String, Peer>()
    val empty get() = pending.isEmpty()

    fun sent(context: Context, peer: Peer) {
        val current = latest?.peer(peer.terminal) ?: peer
        if (!current.running && current.turn > peer.turn) return
        pending[peer.terminal] = current
        if (!foreground) start(context)
    }

    fun update(tree: Tree, notify: ((Peer) -> Unit)? = null) {
        if (!tree.online) return
        latest = tree
        for ((terminal, previous) in pending.toMap()) {
            val peer = tree.peer(terminal)
            when {
                peer == null -> pending.remove(terminal)
                peer.running -> pending[terminal] = peer
                previous.running || peer.turn > previous.turn || peer.statusMs > previous.statusMs -> {
                    pending.remove(terminal)
                    if (!foreground) notify?.invoke(peer)
                }
            }
        }
    }

    fun resume(context: Context) {
        foreground = true
        service?.let { context.stopService(it) }
        service = null
    }

    fun leave(context: Context) {
        foreground = false
        start(context)
    }

    private fun start(context: Context) {
        // A send receipt can precede the first working event. Only hand off active peers.
        pending.entries.removeAll { !it.value.running }
        if (empty || service != null || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        try {
            val intent = Intent(context, ReplyWatchService::class.java)
            context.startForegroundService(intent)
            service = intent
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.w("Herdr", "Android declined the reply watch after leaving Herdr", e)
        }
    }
}

class ReplyWatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager by lazy { getSystemService(NotificationManager::class.java)!! }
    private var watch: Job? = null

    override fun onCreate() {
        super.onCreate()
        IrohTransport.init(applicationContext)
        MachineStore.init(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        manager.createNotificationChannels(listOf(
            NotificationChannel(WATCH, "Waiting for a reply", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(REPLIES, "Replies", NotificationManager.IMPORTANCE_DEFAULT)
        ))
        startForeground(1, Notification.Builder(this, WATCH).setSmallIcon(R.drawable.mark)
            .setContentTitle("Waiting for a reply").setOngoing(true).build())
        if (ReplyWatches.empty) stopSelf()
        else if (watch?.isActive != true) watch = scope.launch {
            try {
                // One spaces stream covers every terminal that has an acknowledged send.
                events(null).takeWhile { event ->
                    if (event is Event.Spaces) ReplyWatches.update(event.tree, ::notifyReply)
                    !ReplyWatches.empty
                }.collect {}
            } finally { stopSelf() }
        }
        return START_NOT_STICKY
    }

    private fun notifyReply(peer: Peer) {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val open = Intent(this, MainActivity::class.java).setIdentifier(peer.terminal)
            .putExtra(OPEN_TERMINAL, peer.terminal).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tap = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(peer.terminal, 2, Notification.Builder(this, REPLIES).setSmallIcon(R.drawable.mark)
            .setContentTitle("${peer.space} / ${peer.name}")
            .setContentText(peer.preview.ifBlank { peer.title }.substringBefore('\n'))
            .setContentIntent(tap).setAutoCancel(true).build())
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
