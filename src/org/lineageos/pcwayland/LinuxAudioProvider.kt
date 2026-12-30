package org.lineageos.pcwayland

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import org.lineageos.pcwayland.core.AppVolume

/**
 * The Linux apps' own Android players, for PcSound's app list (README, "Audio"): with
 * `pc_linux_audio_per_app` on, each Linux app plays on an AudioTrack of its own, all of them owned by this app's
 * uid, so Android's per-app volume cannot tell them apart. PcSound lists them from here and sets their volume and
 * output here. Only the system app id of this user may call it.
 *   get_players | set_volume(player, volume: 0 to 100) | set_output(player, output: "type,address", empty for the system's)
 * Each answers with the players now: players[] (keys: "<container>/<app>" for an app's own player, "<container>"
 * for the container's default sink, which carries the sound of the apps without one), names[] (the app's launcher
 * entry's name when one matched, a Flatpak's by its app id; this app's label for a default sink), containers[],
 * binaries[], player_ids[] (AudioPlaybackConfiguration's interface ids, 0 while a player is idle), volumes[],
 * outputs[] and shortcuts[] (the launcher entry's id, whose icon is content://org.lineageos.pcwayland.apps/icon/<id>;
 * empty when none matched). content://org.lineageos.pcwayland.audio/players changes when a player comes, goes or
 * starts a new track.
 */
class LinuxAudioProvider : ContentProvider() {
    private val audio get() = (context!!.applicationContext as WaylandApp).audio

    private val methods: Map<String, (Bundle?) -> Unit> = mapOf(
        METHOD_GET_PLAYERS to { _ -> },
        METHOD_SET_VOLUME to { extras ->
            audio.saveVolume(extras?.getString(KEY_PLAYER).orEmpty(), extras?.getInt(KEY_VOLUME, AppVolume.FULL) ?: AppVolume.FULL)
        },
        METHOD_SET_OUTPUT to { extras -> audio.saveOutput(extras?.getString(KEY_PLAYER).orEmpty(), extras?.getString(KEY_OUTPUT).orEmpty()) },
    )

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (UserHandle.getAppId(Binder.getCallingUid()) != Process.SYSTEM_UID) return null
        val change = methods[method] ?: return null
        change(extras)
        return buildPlayers()
    }

    private fun buildPlayers(): Bundle {
        val players = audio.players()
        return Bundle().apply {
            putStringArray(KEY_PLAYERS, players.map { it.key }.toTypedArray())
            putStringArray(KEY_NAMES, players.map { it.name }.toTypedArray())
            putStringArray(KEY_CONTAINERS, players.map { it.container }.toTypedArray())
            putStringArray(KEY_BINARIES, players.map { it.binary }.toTypedArray())
            putIntArray(KEY_PLAYER_IDS, players.map { it.playerId }.toIntArray())
            putIntArray(KEY_VOLUMES, players.map { it.volume }.toIntArray())
            putStringArray(KEY_OUTPUTS, players.map { it.output }.toTypedArray())
            putStringArray(KEY_SHORTCUTS, players.map { it.shortcut }.toTypedArray())
        }
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0

    companion object {
        private const val AUTHORITY = "org.lineageos.pcwayland.audio"
        val PLAYERS_URI: Uri = Uri.parse("content://$AUTHORITY/players")

        const val METHOD_GET_PLAYERS = "get_players"
        const val METHOD_SET_VOLUME = "set_volume"
        const val METHOD_SET_OUTPUT = "set_output"
        const val KEY_PLAYER = "player"
        const val KEY_VOLUME = "volume"
        const val KEY_OUTPUT = "output"
        const val KEY_PLAYERS = "players"
        const val KEY_NAMES = "names"
        const val KEY_CONTAINERS = "containers"
        const val KEY_BINARIES = "binaries"
        const val KEY_PLAYER_IDS = "player_ids"
        const val KEY_VOLUMES = "volumes"
        const val KEY_OUTPUTS = "outputs"
        const val KEY_SHORTCUTS = "shortcuts"
    }
}
